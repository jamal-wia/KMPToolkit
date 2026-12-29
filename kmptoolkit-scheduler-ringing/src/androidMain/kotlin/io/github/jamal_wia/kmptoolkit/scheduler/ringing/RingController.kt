package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.util.Log
import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmHandler
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import io.github.jamal_wia.kmptoolkit.scheduler.alarmCancellationCheck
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

    /** Numbers every repost apart, so that one asked after a removal never reads as an earlier one. */
    private var repostCount: Int = 0 // only under the lock of the core

    /** Fired alarms in the list that have not yet been given their service or fallback. */
    private val launching: MutableStateFlow<Int> = MutableStateFlow(0)

    /** The alarm ids of accepted service starts that the service has not received yet. */
    private val pendingStarts: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())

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

    override suspend fun snooze(id: String): Boolean = core.transition {
        val outcome: SnoozeOutcome = snooze(id)
        after(id, outcome)
        outcome is SnoozeOutcome.Armed
    }

    override suspend fun cancel(id: String) {
        core.cancel(id) { ended ->
            remove(id)
            releaseStartIfSilent()
            if (ended != null) emit(AlarmRingingEvent.Stopped(id, AlarmStopReason.Cancel))
        }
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
    @OptIn(ToolkitInternalApi::class)
    private suspend fun fire(fired: ScheduledAlarm) {
        var told: Deferred<Unit>? = null
        var counted = false
        var onlyNotification = false
        try {
            val outcome: StartOutcome = core.start(
                fired,
                ::present,
                ::behaviour,
                dropped = alarmCancellationCheck(),
            ) { outcome ->
                if (outcome is StartOutcome.Started) told = started(outcome.ring)
                if (outcome != StartOutcome.Cancelled) {
                    launching.update { it + 1 }
                    counted = true
                }
            }
            val ring: Ring = when (outcome) {
                is StartOutcome.Started -> outcome.ring
                is StartOutcome.Updated -> outcome.ring
                StartOutcome.Cancelled -> return
            }
            val started: Boolean = !device.serviceBlocked() && startService(fired, ring)
            core.transition {
                // In this step, so that a service that quits meanwhile leaves the fallback to this call.
                launching.update { it - 1 }
                counted = false
                onlyNotification = !started && !serviceRunning.value
                // Ended meanwhile: whoever did it has cleaned up and told the listener.
                val current: Ring = ring(ring.id) ?: return@transition
                val problems: Set<RingingProblem> = problemsOf(current, channelFor(onlyNotification))
                var nothing = false
                if (onlyNotification) {
                    fallbacks.update { it + current.id }
                    nothing = !fallBack(current)
                }
                if (onlyNotification || problems.isNotEmpty()) {
                    told = emit(AlarmRingingEvent.Degraded(current.id, problems, onlyNotification))
                }
                if (nothing) told = emit(AlarmRingingEvent.Stopped(current.id, AlarmStopReason.NothingToShow))
            }
        } finally {
            if (counted) launching.update { it - 1 }
        }
        // Without a service only the broadcast keeps the process alive; with one, holding it would
        // hold back the next alarm and the Stop button.
        if (onlyNotification) told?.let { awaitDelivery(it) }
    }

    private fun started(ring: Ring): Deferred<Unit> {
        // The service posts it even if it equals a ring of this id that ended before the service looked.
        if (serviceRunning.value) bumpRepost(ring.id)
        return emit(AlarmRingingEvent.Started(ring.ringingAlarm))
    }

    /** A ring whose process died, brought back by its intent, unless it was answered meanwhile. */
    suspend fun restore(fired: ScheduledAlarm) {
        core.start(fired, ::present, ::behaviour, resumed = true) { outcome ->
            if (outcome is StartOutcome.Started) started(outcome.ring)
        }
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
        core.transition {
            fallBackRings()
            releaseStart()
        }
    }

    /**
     * The service has quit on an empty list. An alarm may have joined while it did, found the service
     * still running and left the ring to it: unless a start is on its way, that ring gets the fallback.
     */
    fun settleAfterQuit() {
        scope.launch {
            guarded {
                core.transition {
                    if (rings.isNotEmpty()) {
                        // The service is read last: it says it runs before it takes its start off the list.
                        val coming: Boolean = launching.value > 0 || pendingStarts.value.isNotEmpty()
                        if (coming || serviceRunning.value) return@transition
                        fallBackRings()
                    }
                    releaseStart()
                }
            }
        }
    }

    private fun RingCore.Transition.fallBackRings() {
        for (ring: Ring in rings) {
            // Claimed in one step: two refusals must not both post and report it.
            if (ring.id in fallbacks.getAndUpdate { it + ring.id }) continue
            val problems: Set<RingingProblem> = problemsOf(ring, config.fallbackChannel.id)
            val shown: Boolean = fallBack(ring)
            emit(AlarmRingingEvent.Degraded(ring.id, problems, onlyNotification = true))
            if (!shown) emit(AlarmRingingEvent.Stopped(ring.id, AlarmStopReason.NothingToShow))
        }
    }

    /** The service took over a fallback ring: its notifications are now the ringing channel's. */
    suspend fun takenOver(ring: Ring) {
        core.transition {
            val current: Ring = ring(ring.id) ?: return@transition
            limit(current.id, deadlineFor(current.options, config.channel.id))
        }
    }

    /**
     * A button or a dismissal. An intent of another process may be about a ring this one does not know,
     * which then is still on screen; one of this process is about an alarm already ended. Returns once
     * the core has decided; where no service keeps the process alive, only after the listener has had
     * the event, or after a while.
     *
     * @param expiresAt when the system takes this notification away by itself, or null.
     */
    suspend fun onAction(
        action: String,
        alarm: ScheduledAlarm,
        ofThisProcess: Boolean,
        expiresAt: Long? = null,
    ): Unit = guarded {
        val told: Deferred<Unit> = answer(action, alarm, ofThisProcess, expiresAt) ?: return@guarded
        if (!serviceRunning.value || core.ringing.value.rings.isEmpty()) awaitDelivery(told)
    }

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
        val expired: Boolean = expiresAt != null && now() >= expiresAt
        return when {
            action == RingIntents.ACTION_SNOOZE -> snoozeButton(alarm, original, ofThisProcess)

            expired -> stopRing(id, AlarmStopReason.Limit, !ofThisProcess, original.fireAtEpochMillis)

            action == RingIntents.ACTION_STOP ->
                stopRing(id, AlarmStopReason.Button, !ofThisProcess, original.fireAtEpochMillis)

            else -> dismissed(alarm, id, core.ringing.value.find(id) == null && !ofThisProcess)
        }
    }

    private suspend fun snoozeButton(
        alarm: ScheduledAlarm,
        original: ScheduledAlarm,
        ofThisProcess: Boolean,
    ): Deferred<Unit>? {
        val id: String = original.id
        // The app's code, so asked before the core is locked.
        val detached: RingPresentation? =
            if (!ofThisProcess && core.ringing.value.find(id) == null) present(original) else null
        return core.transition {
            when {
                ring(id) != null -> after(id, snooze(id, original.fireAtEpochMillis))
                detached != null -> after(id, snoozeDetached(alarm, detached))
                else -> {
                    remove(id)
                    null
                }
            }
        }
    }

    /** A swiped notification is posted again. */
    private suspend fun dismissed(alarm: ScheduledAlarm, id: String, orphan: Boolean): Deferred<Unit>? {
        if (!orphan) {
            core.transition { repost(id) }
            return null
        }
        restore(alarm)
        return core.transition {
            val restored: Ring = ring(id) ?: return@transition null
            val problems: Set<RingingProblem> = problemsOf(restored, config.fallbackChannel.id)
            fallbacks.update { it + id }
            if (fallBack(restored)) return@transition null
            emit(AlarmRingingEvent.Degraded(id, problems, onlyNotification = true))
            emit(AlarmRingingEvent.Stopped(id, AlarmStopReason.NothingToShow))
        }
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
        // Before the call: the service may receive the start before the call returns.
        pendingStarts.update { it + ring.id }
        // Null: the system dropped the start without saying why.
        val accepted: Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        } != null
        if (!accepted) refusedStart(ring.id)
        accepted
    } catch (exception: Exception) {
        // ForegroundServiceStartNotAllowedException and SecurityException among them.
        log(exception)
        refusedStart(ring.id)
        false
    }

    private fun refusedStart(id: String) {
        startReceived(id)
        releaseStart()
    }

    /** The service has the start of [id], or there will be none. */
    fun startReceived(id: String) {
        pendingStarts.update { it - id }
    }

    /** What takes over the screen for [ring]; travels with its service intent. */
    fun screenOf(ring: Ring): PendingIntent? =
        RingScreens.intentFor(context, ring.options.screen, ring.alarm, config.notificationId)

    /** Posts the fallback of a claimed ring, or ends it and answers false where nothing can be shown. */
    private fun RingCore.Transition.fallBack(ring: Ring): Boolean {
        if (!device.canNotify(config.fallbackChannel.id)) {
            stop(ring.id, ring.alarm.fireAtEpochMillis)
            remove(ring.id)
            return false
        }
        val deadline: RingDeadline? = deadlineFor(ring.options, config.fallbackChannel.id)
        limit(ring.id, deadline)
        postFallback(ring, deadline)
        if (serviceRunning.value) {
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
        val number: Int = ++repostCount
        reposts.update { it + (id to number) }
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
    ): Deferred<Unit>? = core.transition {
        // An answer to an occurrence that is over leaves the one ringing now, and its notification, alone.
        val another: Boolean = ringsAnother(id, occurrence)
        val ended: Ring? = stop(id, occurrence)
        if (another) return@transition null
        remove(id)
        releaseStartIfSilent()
        if (ended != null || tellAnyway) emit(AlarmRingingEvent.Stopped(id, reason)) else null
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

    private fun onLimit(outcome: LimitOutcome) {
        val id: String = outcome.ring.id
        when (outcome) {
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
