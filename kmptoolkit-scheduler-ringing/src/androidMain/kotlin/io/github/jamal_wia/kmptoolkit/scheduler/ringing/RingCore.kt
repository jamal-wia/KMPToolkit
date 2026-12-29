package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmFailure
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduleResult
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** How long a ring may last and what happens then. */
internal data class RingDeadline(val after: Duration, val action: Action) {

    enum class Action { Stop, Snooze }

    init {
        require(after.isPositive()) { "A ring limit must be positive, was $after." }
    }
}

internal sealed interface SnoozeOutcome {
    data object NotRinging : SnoozeOutcome
    data object NotOffered : SnoozeOutcome

    /** The snooze is armed and the ring is over. */
    data class Armed(val untilEpochMillis: Long, val result: AlarmScheduleResult.Armed) : SnoozeOutcome

    /** Nothing was armed; the alarm keeps ringing. */
    data class Refused(val result: AlarmScheduleResult.Failed) : SnoozeOutcome
}

/** What a passed [RingDeadline] did. */
internal sealed interface LimitOutcome {
    val ring: Ring

    data class Stopped(override val ring: Ring) : LimitOutcome

    data class Snoozed(override val ring: Ring, val snooze: SnoozeOutcome.Armed) : LimitOutcome

    /** The snooze was refused: the alarm keeps ringing and the limit runs again. */
    data class SnoozeRefused(override val ring: Ring, val result: AlarmScheduleResult.Failed) : LimitOutcome
}

/**
 * Which alarms ring, and every transition between ringing, snoozed and gone. It makes no sound and
 * shows nothing: whoever does follows [ringing].
 *
 * The operations are serialised, so a cancel cannot be overtaken by a snooze in flight, and an alarm
 * that fires during its own snooze rings afterwards instead of being removed with the old ring.
 *
 * @param timers runs the ring limits; cancelling it drops them.
 * @param onLimit told what a passed limit did, outside the lock.
 */
internal class RingCore(
    private val scheduler: () -> AlarmScheduler,
    private val snoozeIds: SnoozeIds,
    private val timers: CoroutineScope,
    private val now: () -> Long,
    private val onLimit: suspend (LimitOutcome) -> Unit,
) {

    private val mutex = Mutex()
    private val state = MutableStateFlow(RingList())
    private val limits: MutableMap<String, Job> = mutableMapOf() // guarded by mutex

    val ringing: StateFlow<RingList> = state.asStateFlow()

    fun isRinging(id: String): Flow<Boolean> = state.map { it.find(id) != null }.distinctUntilChanged()

    /**
     * Starts the ring of a fired alarm, a snooze included. A second firing of an id that rings
     * updates it and leaves its place and its limit.
     *
     * [presentation] and [deadline] are consumer code and run before the lock; what they throw
     * propagates and changes nothing.
     */
    suspend fun start(
        fired: ScheduledAlarm,
        presentation: (ScheduledAlarm) -> RingPresentation,
        deadline: (RingPresentation) -> RingDeadline?,
    ) {
        val alarm: ScheduledAlarm = snoozeIds.originalOf(fired)
        val ring = Ring(alarm, presentation(alarm))
        val limit: RingDeadline? = deadline(ring.presentation)
        mutex.withLock {
            val isNew: Boolean = state.value.find(ring.id) == null
            state.update { it.started(ring) }
            if (isNew && limit != null) startLimit(ring.id, limit)
        }
    }

    suspend fun stop(id: String) {
        mutex.withLock { end(id) }
    }

    suspend fun snooze(id: String): SnoozeOutcome = mutex.withLock { snoozeLocked(id) }

    suspend fun cancel(id: String) {
        mutex.withLock {
            // One step: a cancellation must not leave the snooze armed or the alarm ringing.
            withContext(NonCancellable) {
                scheduler().cancelAll(listOf(id, snoozeIds.snoozeId(id)))
                end(id)
            }
        }
    }

    private fun end(id: String) {
        limits.remove(id)?.cancel()
        state.update { it.ended(id) }
    }

    private suspend fun snoozeLocked(id: String): SnoozeOutcome {
        val ring: Ring = state.value.find(id) ?: return SnoozeOutcome.NotRinging
        val duration: Duration = ring.presentation.snooze?.duration ?: return SnoozeOutcome.NotOffered
        val until: Long = now() + duration.inWholeMilliseconds
        return when (val result: AlarmScheduleResult = scheduler().schedule(snoozeIds.snoozeOf(ring.alarm, until))) {
            is AlarmScheduleResult.Failed -> SnoozeOutcome.Refused(result)
            is AlarmScheduleResult.Armed -> {
                end(id)
                SnoozeOutcome.Armed(until, result)
            }
        }
    }

    private fun startLimit(id: String, limit: RingDeadline) {
        // Lazy, so the job is registered before it can run.
        val job: Job = timers.launch(start = CoroutineStart.LAZY) {
            delay(limit.after)
            expire(id, limit)
        }
        limits[id] = job
        job.start()
    }

    private suspend fun expire(id: String, limit: RingDeadline) {
        val self: Job = currentCoroutineContext().job
        val outcome: LimitOutcome = mutex.withLock {
            if (limits[id] !== self) return
            // Out of the map first: ending the ring must not cancel the job that is ending it.
            limits.remove(id)
            val ring: Ring = state.value.find(id) ?: return
            when (limit.action) {
                RingDeadline.Action.Stop -> {
                    end(id)
                    LimitOutcome.Stopped(ring)
                }

                RingDeadline.Action.Snooze -> when (val snooze: SnoozeOutcome = snoozeAtLimit(id)) {
                    is SnoozeOutcome.Armed -> LimitOutcome.Snoozed(ring, snooze)
                    is SnoozeOutcome.Refused -> {
                        startLimit(id, limit)
                        LimitOutcome.SnoozeRefused(ring, snooze.result)
                    }

                    SnoozeOutcome.NotOffered, SnoozeOutcome.NotRinging -> {
                        end(id)
                        LimitOutcome.Stopped(ring)
                    }
                }
            }
        }
        onLimit(outcome)
    }

    /** Nobody is there to catch what a scheduler throws from a timer, so it counts as a refusal. */
    private suspend fun snoozeAtLimit(id: String): SnoozeOutcome = try {
        snoozeLocked(id)
    } catch (exception: Exception) {
        if (exception is CancellationException) currentCoroutineContext().ensureActive()
        SnoozeOutcome.Refused(AlarmScheduleResult.Failed(AlarmFailure.PlatformError(exception.message)))
    }
}
