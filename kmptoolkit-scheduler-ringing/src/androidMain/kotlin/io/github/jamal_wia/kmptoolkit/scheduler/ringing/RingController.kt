package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmHandler
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The process-wide side of the Android ringing: it turns fired alarms and button presses into
 * [RingCore] transitions, keeps the fallback notifications and tells the listener. Sound, vibration and
 * the notifications of a running ring are [AlarmRingService]'s, which follows the core.
 */
internal class RingController(
    private val context: Context,
    scheduler: () -> AlarmScheduler,
    val config: AndroidAlarmRingingConfig,
    private val presentations: RingPresentationResolver,
    private val listener: AlarmRingingListener,
    background: CoroutineDispatcher = Dispatchers.Default,
    val main: CoroutineDispatcher = MainLooperDispatcher(),
    now: () -> Long = System::currentTimeMillis,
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

    override suspend fun stop(id: String): Unit = stopRing(id, AlarmStopReason.Request, tellAnyway = false)

    override suspend fun snooze(id: String): Boolean = after(id, core.snooze(id))

    override suspend fun cancel(id: String) {
        var ended: Ring? = null
        try {
            ended = core.cancel(id)
        } finally {
            remove(id)
        }
        if (ended != null) emit(AlarmRingingEvent.Stopped(id, AlarmStopReason.Cancel))
    }

    override fun isRinging(id: String): Flow<Boolean> = core.isRinging(id)

    override suspend fun readiness(): Set<RingingProblem> = device.problems(config.channel.id)

    /** A fired alarm: start the ring, then the service, or the fallback where it may not run. */
    private suspend fun fire(fired: ScheduledAlarm) {
        val outcome: StartOutcome = core.start(fired, ::present, ::behaviour)
        val ring: Ring = when (outcome) {
            is StartOutcome.Started -> outcome.ring
            is StartOutcome.Updated -> outcome.ring
            StartOutcome.Cancelled -> return
        }
        // The last event is awaited: without a service only the broadcast keeps the process alive.
        var told: Deferred<Unit>? = null
        if (outcome is StartOutcome.Started) told = emit(AlarmRingingEvent.Started(ring.ringingAlarm))
        val problems: Set<RingingProblem> = problemsOf(ring)
        val started: Boolean = !device.serviceBlocked() && startService(fired)
        val onlyNotification: Boolean = !started && !serviceRunning.value
        if (onlyNotification) fallBack(ring)
        if (onlyNotification || problems.isNotEmpty()) {
            told = emit(AlarmRingingEvent.Degraded(ring.id, problems, onlyNotification))
        }
        told?.await()
    }

    /** A ring whose process died, brought back by its intent. */
    suspend fun restore(fired: ScheduledAlarm) {
        val outcome: StartOutcome = core.start(fired, ::present, ::behaviour)
        if (outcome is StartOutcome.Started) emit(AlarmRingingEvent.Started(outcome.ring.ringingAlarm))
    }

    /** The service could not go to the foreground: every ring needs its own notification. */
    suspend fun serviceRefused(fired: ScheduledAlarm, ofThisProcess: Boolean) {
        if (!ofThisProcess) restore(fired)
        for (ring: Ring in core.ringing.value.rings) {
            if (ring.id in fallbacks.value) continue
            fallBack(ring)
            emit(AlarmRingingEvent.Degraded(ring.id, problemsOf(ring), onlyNotification = true))
        }
    }

    /**
     * A button or a dismissal. An intent of another process may be about a ring this one does not know,
     * which then is still on screen; one of this process is about an alarm already ended.
     */
    suspend fun onAction(action: String, alarm: ScheduledAlarm, ofThisProcess: Boolean): Unit = guarded {
        val id: String = originalOf(alarm).id
        val known: Boolean = core.ringing.value.find(id) != null
        when (action) {
            RingIntents.ACTION_STOP -> stopRing(id, AlarmStopReason.Button, tellAnyway = !ofThisProcess)

            RingIntents.ACTION_SNOOZE -> when {
                known -> after(id, core.snooze(id))
                !ofThisProcess -> after(id, core.snoozeDetached(alarm, present(originalOf(alarm))))
                else -> remove(id)
            }

            RingIntents.ACTION_DISMISSED -> {
                if (!known && !ofThisProcess) {
                    restore(alarm)
                    core.ringing.value.find(id)?.let { fallBack(it) }
                } else {
                    repost(id)
                }
            }
        }
    }

    private fun present(alarm: ScheduledAlarm): RingPresentation = try {
        presentations.presentationFor(alarm)
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: Exception) {
        log(exception)
        // A blank stop label: no button, and a touch of the notification stops.
        RingPresentation(title = alarm.notification.title, stopLabel = "", body = alarm.notification.body)
    }

    private fun behaviour(presentation: RingPresentation): RingBehaviour {
        val options: AndroidRingOptions = optionsOf(presentation)
        var deadline: RingDeadline? = options.limit?.let { limit ->
            RingDeadline(
                limit.after,
                when (limit.action) {
                    RingLimitAction.Stop -> RingDeadline.Action.Stop
                    RingLimitAction.Snooze -> RingDeadline.Action.Snooze
                },
            )
        }
        // A ring nobody can see or answer must not go on.
        if (!device.canNotify(config.channel.id) && (deadline == null || deadline.after > UNSEEN_LIMIT)) {
            deadline = RingDeadline(UNSEEN_LIMIT, RingDeadline.Action.Stop)
        }
        return RingBehaviour(
            deadline = deadline,
            sounds = options.sound != RingSound.Silent,
            vibrates = options.vibration != RingVibration.None,
        )
    }

    private fun problemsOf(ring: Ring): Set<RingingProblem> =
        device.problems(config.channel.id).filterNot { problem ->
            (problem == RingingProblem.VibratePermission && !ring.behaviour.vibrates) ||
                (problem == RingingProblem.FullScreenIntent && ring.options.screen == RingScreen.None)
        }.toSet()

    private fun startService(fired: ScheduledAlarm): Boolean = try {
        val intent: Intent = RingIntents.service(context, fired, process, config)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
        true
    } catch (exception: Exception) {
        // ForegroundServiceStartNotAllowedException and SecurityException among them.
        log(exception)
        false
    }

    private suspend fun fallBack(ring: Ring) {
        if (!device.canNotify(config.fallbackChannel.id)) {
            // Nothing can be shown or played, so nothing rings.
            core.stop(ring.id)
            return
        }
        fallbacks.update { it + ring.id }
        notifications.postFallback(ring)
        // It may have been ended while this was posted.
        if (core.ringing.value.find(ring.id) == null) remove(ring.id)
    }

    private fun repost(id: String) {
        val ring: Ring = core.ringing.value.find(id) ?: return
        if (serviceRunning.value) {
            reposts.update { it + (id to (it[id] ?: 0) + 1) }
        } else if (id in fallbacks.value) {
            notifications.postFallback(ring)
        }
    }

    private fun remove(id: String) {
        fallbacks.update { it - id }
        notifications.cancel(id)
    }

    private suspend fun stopRing(id: String, reason: AlarmStopReason, tellAnyway: Boolean) {
        val ended: Ring? = core.stop(id)
        remove(id)
        if (ended != null || tellAnyway) emit(AlarmRingingEvent.Stopped(id, reason))
    }

    private fun after(id: String, outcome: SnoozeOutcome): Boolean = when (outcome) {
        is SnoozeOutcome.Armed -> {
            remove(id)
            emit(snoozed(id, outcome))
            true
        }

        is SnoozeOutcome.Refused -> {
            // Pressing a button may have silenced the notification; show it anew.
            repost(id)
            emit(AlarmRingingEvent.SnoozeRefused(id, outcome.result))
            false
        }

        SnoozeOutcome.NotOffered, SnoozeOutcome.NotRinging -> false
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
        told.await()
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

    private suspend fun guarded(block: suspend () -> Unit) {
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
    }
}

internal fun optionsOf(presentation: RingPresentation): AndroidRingOptions =
    presentation.platform as? AndroidRingOptions ?: AndroidRingOptions()

internal val Ring.options: AndroidRingOptions get() = optionsOf(presentation)

internal val Ring.ringingAlarm: RingingAlarm get() = RingingAlarm(alarm, presentation)
