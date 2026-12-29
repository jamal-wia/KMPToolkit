package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.util.Log
import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmHandler
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The process-wide side of the Android ringing: it turns fired alarms and button presses into
 * [RingCore] transitions, keeps the fallback notifications and tells the listener. Sound, vibration and
 * the notifications of a running ring are [AlarmRingService]'s, which follows the core.
 */
@OptIn(ToolkitInheritanceApi::class)
internal class RingController(
    private val context: Context,
    scheduler: () -> AlarmScheduler,
    val config: AndroidAlarmRingingConfig,
    private val presentations: RingPresentationResolver,
    private val listener: AlarmRingingListener,
    background: CoroutineDispatcher = Dispatchers.Default,
    val main: CoroutineDispatcher = MainLooperDispatcher(),
    private val now: () -> Long = System::currentTimeMillis,
    val players: RingPlayers = AndroidRingPlayers(context),
) : AndroidAlarmRinging {

    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + background)

    /** Marks the intents this process writes. */
    val process: String = UUID.randomUUID().toString()

    val device: RingDevice = RingDevice(context)
    val notifications: RingNotifications = RingNotifications(context, config, process)

    private val snoozeIds = SnoozeIds(config.snoozeIdSuffix)

    val core: RingCore = RingCore(scheduler, snoozeIds, scope, now, ::onLimit, ::log)

    /** Set by the running service. While it is, a new ring needs no fallback: the service follows it. */
    val serviceRunning: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /** The ids rung by a fallback notification. */
    val fallbacks: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())

    /** Bumped to have the service post an alarm's notification again. */
    val reposts: MutableStateFlow<Map<String, Int>> = MutableStateFlow(emptyMap())

    /**
     * Keeps the phone awake from the broadcast, or a redelivery, until the service holds its own lock:
     * the system may sleep as soon as the broadcast ends, before the service has started.
     */
    private val handover: Lazy<PowerManager.WakeLock> = lazy {
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kmptoolkit:ringing-start")
            .apply { setReferenceCounted(false) }
    }

    private val resuming: MutableStateFlow<Set<Job>> = MutableStateFlow(emptySet())

    private class Delivery(val event: AlarmRingingEvent, val done: CompletableDeferred<Unit>)

    private val events: Channel<Delivery> = Channel(Channel.UNLIMITED)

    init {
        notifications.createChannels()
        scope.launch {
            for (delivery: Delivery in events) {
                guarded { listener.onEvent(delivery.event) }
                delivery.done.complete(Unit)
            }
        }
    }

    override val ringing: StateFlow<List<RingingAlarm>> get() = core.alarms

    override fun originalOf(alarm: ScheduledAlarm): ScheduledAlarm = snoozeIds.originalOf(alarm)

    override fun handler(type: String): AlarmHandler {
        val handled: String = type
        return object : AlarmHandler {
            override val type: String = handled

            // A throwable out of a handler ends the process.
            override suspend fun onFire(alarm: ScheduledAlarm): Unit = guarded { fire(alarm) }
        }
    }

    override suspend fun stop(id: String) {
        stopRing(id, AlarmStopReason.Request, tellAnyway = false, occurrence = null)
    }

    override suspend fun snooze(id: String): Boolean {
        val outcome: SnoozeOutcome = core.snooze(id)
        after(id, outcome)
        return outcome is SnoozeOutcome.Armed
    }

    override suspend fun cancel(id: String) {
        var ended: Ring? = null
        try {
            ended = core.cancel(id)
        } finally {
            remove(id)
            releaseStartIfSilent()
        }
        if (ended != null) emit(AlarmRingingEvent.Stopped(id, AlarmStopReason.Cancel))
    }

    override fun isRinging(id: String): Flow<Boolean> = core.isRinging(id)

    override suspend fun readiness(): Set<RingingProblem> = buildSet {
        addAll(device.problems(config.channel.id))
        if (!device.canNotify(config.fallbackChannel.id)) add(RingingProblem.NotificationsOff)
    }

    fun holdForStart() {
        if (device.has(Manifest.permission.WAKE_LOCK)) handover.value.acquire(START_TIMEOUT.inWholeMilliseconds)
    }

    fun releaseStart() {
        if (handover.isInitialized() && handover.value.isHeld) handover.value.release()
    }

    private fun releaseStartIfSilent() {
        if (core.ringing.value.rings.isEmpty()) releaseStart()
    }

    /** A fired alarm: start the ring, then the service, or the fallback where it may not run. */
    private suspend fun fire(fired: ScheduledAlarm) {
        val outcome: StartOutcome = core.start(fired, ::present, ::behaviour)
        val ring: Ring = when (outcome) {
            is StartOutcome.Started -> outcome.ring
            is StartOutcome.Updated -> outcome.ring
            StartOutcome.Cancelled -> return
        }
        var told: Deferred<Unit>? = null
        if (outcome is StartOutcome.Started) told = emit(AlarmRingingEvent.Started(ring.ringingAlarm))
        val started: Boolean = !device.serviceBlocked() && startService(fired, ring)
        val onlyNotification: Boolean = !started && !serviceRunning.value
        val problems: Set<RingingProblem> = problemsOf(ring, channelFor(onlyNotification))
        var nothing = false
        if (onlyNotification) {
            fallbacks.update { it + ring.id }
            nothing = !fallBack(ring)
        }
        if (onlyNotification || problems.isNotEmpty()) {
            told = emit(AlarmRingingEvent.Degraded(ring.id, problems, onlyNotification))
        }
        if (nothing) told = emit(AlarmRingingEvent.Stopped(ring.id, AlarmStopReason.NothingToShow))
        // Without a service only the broadcast keeps the process alive.
        told?.let { awaitDelivery(it) }
    }

    /** A ring whose process died, brought back by its intent, unless it was answered meanwhile. */
    suspend fun restore(fired: ScheduledAlarm) {
        val outcome: StartOutcome = core.start(fired, ::present, ::behaviour, resumed = true)
        if (outcome is StartOutcome.Started) emit(AlarmRingingEvent.Started(outcome.ring.ringingAlarm))
    }

    /**
     * [restore] on the controller's own scope: a service that stops meanwhile must not take the ring
     * with it, and [fallBackAll] waits for it.
     */
    fun resume(fired: ScheduledAlarm): Job {
        val job: Job = scope.launch { guarded { restore(fired) } }
        resuming.update { it + job }
        job.invokeOnCompletion { resuming.update { it - job } }
        return job
    }

    /** The service could not go to the foreground: every ring needs its own notification. */
    suspend fun fallBackAll() {
        resuming.value.joinAll()
        for (ring: Ring in core.ringing.value.rings) {
            // Claimed in one step: two refusals must not both post and report it.
            if (ring.id in fallbacks.getAndUpdate { it + ring.id }) continue
            val problems: Set<RingingProblem> = problemsOf(ring, config.fallbackChannel.id)
            val shown: Boolean = fallBack(ring)
            emit(AlarmRingingEvent.Degraded(ring.id, problems, onlyNotification = true))
            if (!shown) emit(AlarmRingingEvent.Stopped(ring.id, AlarmStopReason.NothingToShow))
        }
        releaseStart()
    }

    /** The service took over a fallback ring: its notifications are now the ringing channel's. */
    suspend fun takenOver(ring: Ring) {
        core.limit(ring.id, deadlineFor(ring.options, config.channel.id))
    }

    /**
     * A button or a dismissal. An intent of another process may be about a ring this one does not know,
     * which then is still on screen; one of this process is about an alarm already ended. Returns once
     * the listener has had the event, or after a while: the broadcast keeps the process alive till then.
     *
     * @param expiresAt when the system takes this notification away by itself, or null.
     */
    suspend fun onAction(
        action: String,
        alarm: ScheduledAlarm,
        ofThisProcess: Boolean,
        expiresAt: Long? = null,
    ): Unit = guarded { answer(action, alarm, ofThisProcess, expiresAt)?.let { awaitDelivery(it) } }

    /**
     * [onAction] without waiting for the listener: returns once the core has decided, with the event
     * still on its way, or null for none. The screen's buttons are free again from then on.
     */
    suspend fun answer(
        action: String,
        alarm: ScheduledAlarm,
        ofThisProcess: Boolean,
        expiresAt: Long? = null,
    ): Deferred<Unit>? {
        val original: ScheduledAlarm = originalOf(alarm)
        val id: String = original.id
        val ring: Ring? = core.ringing.value.find(id)
        val expired: Boolean = expiresAt != null && now() >= expiresAt
        return when {
            action == RingIntents.ACTION_SNOOZE -> when {
                ring != null -> after(id, core.snooze(id))
                !ofThisProcess -> after(id, core.snoozeDetached(alarm, present(original)))
                else -> {
                    remove(id)
                    null
                }
            }

            expired -> stopRing(id, AlarmStopReason.Limit, !ofThisProcess, original.fireAtEpochMillis)

            action == RingIntents.ACTION_STOP ->
                stopRing(id, AlarmStopReason.Button, !ofThisProcess, original.fireAtEpochMillis)

            else -> dismissed(alarm, id, ring == null && !ofThisProcess)
        }
    }

    /** A swiped notification is posted again. */
    private suspend fun dismissed(alarm: ScheduledAlarm, id: String, orphan: Boolean): Deferred<Unit>? {
        if (!orphan) {
            repost(id)
            return null
        }
        restore(alarm)
        val restored: Ring = core.ringing.value.find(id) ?: return null
        val problems: Set<RingingProblem> = problemsOf(restored, config.fallbackChannel.id)
        fallbacks.update { it + id }
        if (fallBack(restored)) return null
        emit(AlarmRingingEvent.Degraded(id, problems, onlyNotification = true))
        return emit(AlarmRingingEvent.Stopped(id, AlarmStopReason.NothingToShow))
    }

    /** The app's presentation of [alarm], never asked on the main thread, or a plain one of its own texts if the resolver throws. */
    fun present(alarm: ScheduledAlarm): RingPresentation = try {
        presentations.presentationFor(alarm)
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: Exception) {
        log(exception)
        // A blank stop label: no button, and a touch of the notification stops.
        RingPresentation(title = alarm.notification.title, stopLabel = "", body = alarm.notification.body)
    }

    private fun channelFor(fallback: Boolean): String =
        if (fallback) config.fallbackChannel.id else config.channel.id

    private fun behaviour(presentation: RingPresentation): RingBehaviour {
        val options: AndroidRingOptions = optionsOf(presentation)
        val fallback: Boolean = !serviceRunning.value && device.serviceBlocked()
        return RingBehaviour(
            deadline = deadlineFor(options, channelFor(fallback)),
            sounds = options.sound != RingSound.Silent,
            vibrates = options.vibration != RingVibration.None,
        )
    }

    /** The limit of a ring shown on [channelId]. */
    private fun deadlineFor(options: AndroidRingOptions, channelId: String): RingDeadline? {
        val own: RingDeadline? = options.limit?.let { limit ->
            RingDeadline(
                limit.after,
                when (limit.action) {
                    RingLimitAction.Stop -> RingDeadline.Action.Stop
                    RingLimitAction.Snooze -> RingDeadline.Action.Snooze
                },
            )
        }
        // A ring nobody can see or answer must not go on.
        return if (!device.canNotify(channelId) && (own == null || own.after > UNSEEN_LIMIT)) {
            RingDeadline(UNSEEN_LIMIT, RingDeadline.Action.Stop)
        } else {
            own
        }
    }

    private fun problemsOf(ring: Ring, channelId: String): Set<RingingProblem> {
        val takesScreen: Boolean = ring.options.screen != RingScreen.None
        return device.problems(channelId).filterNot { problem ->
            (problem == RingingProblem.VibratePermission && !ring.behaviour.vibrates) ||
                (problem == RingingProblem.FullScreenIntent && !takesScreen)
        }.toSet()
    }

    private fun startService(fired: ScheduledAlarm, ring: Ring): Boolean = try {
        val intent: Intent = RingIntents.service(context, fired, process, config, screenOf(ring))
        holdForStart()
        // Null: the system dropped the start without saying why.
        val accepted: Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        } != null
        if (!accepted) releaseStart()
        accepted
    } catch (exception: Exception) {
        // ForegroundServiceStartNotAllowedException and SecurityException among them.
        log(exception)
        releaseStart()
        false
    }

    /** What takes over the screen for [ring]; travels with its service intent. */
    fun screenOf(ring: Ring): PendingIntent? =
        RingScreens.intentFor(context, ring.options.screen, ring.alarm, config.notificationId)

    /** Posts the fallback of a claimed ring, or ends it and answers false where nothing can be shown. */
    private suspend fun fallBack(ring: Ring): Boolean {
        if (!device.canNotify(config.fallbackChannel.id)) {
            core.stop(ring.id, ring.alarm.fireAtEpochMillis)
            remove(ring.id)
            return false
        }
        val deadline: RingDeadline? = deadlineFor(ring.options, config.fallbackChannel.id)
        core.limit(ring.id, deadline)
        postFallback(ring, deadline)
        if (core.ringing.value.find(ring.id) == null) {
            // Ended while this was posted.
            remove(ring.id)
        } else if (serviceRunning.value) {
            // The service came up meanwhile: what was just posted must not sound beside it.
            remove(ring.id)
            bumpRepost(ring.id)
        }
        return true
    }

    private fun postFallback(ring: Ring, deadline: RingDeadline?) {
        val expiresAt: Long? = deadline
            ?.takeIf { it.action == RingDeadline.Action.Stop }
            ?.let { now() + it.after.inWholeMilliseconds }
        notifications.postFallback(ring, expiresAt, now())
    }

    private fun repost(id: String) {
        val ring: Ring = core.ringing.value.find(id) ?: return
        if (serviceRunning.value) {
            bumpRepost(id)
        } else if (id in fallbacks.value) {
            postFallback(ring, ring.behaviour.deadline)
        }
    }

    private fun bumpRepost(id: String) {
        reposts.update { it + (id to (it[id] ?: 0) + 1) }
    }

    private fun remove(id: String) {
        fallbacks.update { it - id }
        reposts.update { it - id }
        notifications.cancel(id)
    }

    private suspend fun stopRing(
        id: String,
        reason: AlarmStopReason,
        tellAnyway: Boolean,
        occurrence: Long?,
    ): Deferred<Unit>? {
        val ended: Ring? = core.stop(id, occurrence)
        remove(id)
        releaseStartIfSilent()
        return if (ended != null || tellAnyway) emit(AlarmRingingEvent.Stopped(id, reason)) else null
    }

    private fun after(id: String, outcome: SnoozeOutcome): Deferred<Unit>? = when (outcome) {
        is SnoozeOutcome.Armed -> {
            remove(id)
            releaseStartIfSilent()
            emit(snoozed(id, outcome))
        }

        is SnoozeOutcome.Refused -> {
            // Pressing a button may have silenced the notification; show it anew.
            repost(id)
            emit(AlarmRingingEvent.SnoozeRefused(id, outcome.result))
        }

        SnoozeOutcome.NotOffered, SnoozeOutcome.NotRinging -> null
    }

    private fun snoozed(id: String, outcome: SnoozeOutcome.Armed): AlarmRingingEvent.Snoozed =
        AlarmRingingEvent.Snoozed(id, outcome.alarm, outcome.untilEpochMillis, outcome.result)

    private suspend fun onLimit(outcome: LimitOutcome) {
        val id: String = outcome.ring.id
        val told: Deferred<Unit> = when (outcome) {
            is LimitOutcome.Stopped -> {
                remove(id)
                emit(AlarmRingingEvent.Stopped(id, AlarmStopReason.Limit))
            }

            is LimitOutcome.Snoozed -> {
                remove(id)
                emit(snoozed(id, outcome.snooze))
            }

            is LimitOutcome.SnoozeRefused -> emit(AlarmRingingEvent.SnoozeRefused(id, outcome.result))
        }
        awaitDelivery(told)
    }

    /** Bounded: a listener that hangs must not hold a broadcast until the system kills the app. */
    private suspend fun awaitDelivery(told: Deferred<Unit>) {
        withTimeoutOrNull(LISTENER_WAIT) { told.await() }
    }

    /** Queues [event]; the result completes once the listener has had it. */
    private fun emit(event: AlarmRingingEvent): Deferred<Unit> {
        val done = CompletableDeferred<Unit>()
        events.trySend(Delivery(event, done))
        return done
    }

    fun log(exception: Exception) {
        Log.w(TAG, exception)
    }

    suspend fun guarded(block: suspend () -> Unit) {
        try {
            block()
        } catch (exception: Exception) {
            if (exception is CancellationException) currentCoroutineContext().ensureActive()
            log(exception)
        }
    }

    private companion object {
        const val TAG: String = "KMPToolkitRinging"
        val UNSEEN_LIMIT = 1.minutes
        val LISTENER_WAIT = 5.seconds
        val START_TIMEOUT = 30.seconds
    }
}

internal fun optionsOf(presentation: RingPresentation): AndroidRingOptions =
    presentation.platform as? AndroidRingOptions ?: AndroidRingOptions()

internal val Ring.options: AndroidRingOptions get() = optionsOf(presentation)

internal val Ring.ringingAlarm: RingingAlarm get() = RingingAlarm(alarm, presentation)
