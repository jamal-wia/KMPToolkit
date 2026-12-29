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

/** What [RingCore.start] did. */
internal sealed interface StartOutcome {
    data class Started(val ring: Ring) : StartOutcome

    /** The id was ringing already. */
    data class Updated(val ring: Ring) : StartOutcome

    /** The id was cancelled while its presentation was being resolved; nothing rings. */
    data object Cancelled : StartOutcome
}

internal sealed interface SnoozeOutcome {
    data object NotRinging : SnoozeOutcome
    data object NotOffered : SnoozeOutcome

    /**
     * The snooze is armed and [ring] is over.
     *
     * @param alarm the snooze as it was armed: scheduling it again, after a reboot, restores it.
     */
    data class Armed(
        val ring: Ring,
        val alarm: ScheduledAlarm,
        val untilEpochMillis: Long,
        val result: AlarmScheduleResult.Armed,
    ) : SnoozeOutcome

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
 * that fires during its own snooze rings afterwards instead of being removed with the old ring. Each
 * one answers what it did, decided under the lock, so two callers never both end one ring.
 *
 * @param timers runs the ring limits. It must live as long as the core, with a `SupervisorJob`: once
 *   it is cancelled no limit runs again, and nothing says so.
 * @param onLimit told what a passed limit did, outside the lock. What it throws is logged.
 * @param log takes what consumer code threw where there is no caller to hand it to.
 */
internal class RingCore(
    private val scheduler: () -> AlarmScheduler,
    private val snoozeIds: SnoozeIds,
    private val timers: CoroutineScope,
    private val now: () -> Long,
    private val onLimit: suspend (LimitOutcome) -> Unit,
    private val log: (Exception) -> Unit,
) {

    private val mutex = Mutex()
    private val state = MutableStateFlow(RingList())
    private val limits: MutableMap<String, Job> = mutableMapOf() // guarded by mutex
    private val starting: MutableSet<Starting> = mutableSetOf() // guarded by mutex

    /**
     * What was ended in this process, as an id and the fire time of that occurrence, or null for every
     * occurrence. Only a resumed ring is held against it: its intent was written by a dead process and
     * may arrive after the user already answered.
     */
    private val answered: MutableStateFlow<Set<Pair<String, Long?>>> = MutableStateFlow(emptySet()) // written under mutex

    /** Changes whenever something is ended; ask [isAnswered]. */
    val answers: StateFlow<Set<Pair<String, Long?>>> = answered.asStateFlow()

    /** A start whose consumer code is still running. */
    private class Starting(val id: String) {
        var cancelled: Boolean = false
    }

    val ringing: StateFlow<RingList> = state.asStateFlow()

    private val published = MutableStateFlow<List<RingingAlarm>>(emptyList())

    /** [ringing] as the public sees it, changed in the same step. */
    val alarms: StateFlow<List<RingingAlarm>> = published.asStateFlow()

    fun isRinging(id: String): Flow<Boolean> = state.map { it.find(id) != null }.distinctUntilChanged()

    /**
     * Starts the ring of a fired alarm, a snooze included.
     *
     * A firing of an id that rings keeps its place. With the same fire time it is a repeated delivery
     * and keeps the limit; with another one it is a new occurrence, whose own limit, or none,
     * replaces the old one.
     *
     * [presentation] and [behaviour] are consumer code and run outside the lock; what they throw
     * propagates and changes nothing. A [cancel] that lands meanwhile wins.
     */
    suspend fun start(
        fired: ScheduledAlarm,
        presentation: (ScheduledAlarm) -> RingPresentation,
        behaviour: (RingPresentation) -> RingBehaviour,
        resumed: Boolean = false,
    ): StartOutcome {
        val alarm: ScheduledAlarm = snoozeIds.originalOf(fired)
        val pending = Starting(alarm.id)
        mutex.withLock {
            if (resumed && isAnswered(alarm)) return StartOutcome.Cancelled
            starting += pending
        }
        try {
            val shown: RingPresentation = presentation(alarm)
            val ring = Ring(alarm, shown, behaviour(shown))
            return mutex.withLock {
                val dropped: Boolean = pending.cancelled || (resumed && isAnswered(alarm))
                if (dropped) StartOutcome.Cancelled else add(ring)
            }
        } finally {
            withContext(NonCancellable) { mutex.withLock { starting -= pending } }
        }
    }

    /**
     * Ends the ring of [id] and returns it, or null if it was not ringing. Either way a ring of it is not
     * resumed afterwards: the one of [occurrence], a fire time, or any for null.
     */
    suspend fun stop(id: String, occurrence: Long? = null): Ring? = mutex.withLock {
        answered.update { it + (id to occurrence) }
        end(id)
    }

    /** Gives the ring of [id] another limit, counted from now; the same limit keeps running. */
    suspend fun limit(id: String, deadline: RingDeadline?): Unit = mutex.withLock {
        val ring: Ring = state.value.find(id) ?: return
        if (ring.behaviour.deadline == deadline) return
        change { it.started(ring.copy(behaviour = ring.behaviour.copy(deadline = deadline))) }
        limits.remove(id)?.cancel()
        deadline?.let { startLimit(id, it) }
    }

    /**
     * Once begun it is finished, whatever happens to the caller: a snooze must not end up both armed
     * and ringing. What the scheduler throws is a [SnoozeOutcome.Refused].
     */
    suspend fun snooze(id: String): SnoozeOutcome = mutex.withLock { snoozeLocked(id) }

    /**
     * Snoozes a ring this process does not hold: its notification outlived the process that posted it.
     * If the id rings after all, that ring is snoozed.
     */
    suspend fun snoozeDetached(fired: ScheduledAlarm, presentation: RingPresentation): SnoozeOutcome = mutex.withLock {
        val alarm: ScheduledAlarm = snoozeIds.originalOf(fired)
        snoozeRing(state.value.find(alarm.id) ?: Ring(alarm, presentation))
    }

    /**
     * Removes the alarm, its snooze and its ring, and returns the ring it ended. The ring ends even if
     * the scheduler throws.
     */
    suspend fun cancel(id: String): Ring? = mutex.withLock {
        starting.filter { it.id == id }.forEach { it.cancelled = true }
        answered.update { it + (id to null) }
        var ended: Ring? = null
        // One step: a cancellation must not leave the snooze armed or the alarm ringing.
        withContext(NonCancellable) {
            try {
                scheduler().cancelAll(listOf(id, snoozeIds.snoozeId(id)))
            } finally {
                ended = end(id)
            }
        }
        ended
    }

    private fun add(ring: Ring): StartOutcome {
        val old: Ring? = state.value.find(ring.id)
        if (old != null && old.alarm.fireAtEpochMillis == ring.alarm.fireAtEpochMillis) {
            // The limit keeps running, so the ring keeps saying what that limit is.
            val kept: Ring = ring.copy(behaviour = ring.behaviour.copy(deadline = old.behaviour.deadline))
            change { it.started(kept) }
            return StartOutcome.Updated(kept)
        }
        change { it.started(ring) }
        limits.remove(ring.id)?.cancel()
        ring.behaviour.deadline?.let { startLimit(ring.id, it) }
        return if (old == null) StartOutcome.Started(ring) else StartOutcome.Updated(ring)
    }

    private fun end(id: String): Ring? {
        limits.remove(id)?.cancel()
        val ring: Ring? = state.value.find(id)
        if (ring != null) answered.update { it + (id to ring.alarm.fireAtEpochMillis) }
        change { it.ended(id) }
        return ring
    }

    /** Whether this occurrence of [alarm] was ended in this process. */
    fun isAnswered(alarm: ScheduledAlarm): Boolean =
        (alarm.id to null) in answered.value || (alarm.id to alarm.fireAtEpochMillis) in answered.value

    private fun change(transition: (RingList) -> RingList) {
        state.update(transition)
        published.value = state.value.rings.map { RingingAlarm(it.alarm, it.presentation) }
    }

    private suspend fun snoozeLocked(id: String): SnoozeOutcome {
        val ring: Ring = state.value.find(id) ?: return SnoozeOutcome.NotRinging
        return snoozeRing(ring)
    }

    private suspend fun snoozeRing(ring: Ring): SnoozeOutcome {
        val duration: Duration = ring.presentation.snooze?.duration ?: return SnoozeOutcome.NotOffered
        return withContext(NonCancellable) {
            val until: Long = now() + duration.inWholeMilliseconds
            val snooze: ScheduledAlarm = snoozeIds.snoozeOf(ring.alarm, until)
            when (val result: AlarmScheduleResult = arm(snooze)) {
                is AlarmScheduleResult.Failed -> SnoozeOutcome.Refused(result)
                is AlarmScheduleResult.Armed -> {
                    answered.update { it + (ring.id to ring.alarm.fireAtEpochMillis) }
                    end(ring.id)
                    SnoozeOutcome.Armed(ring, snooze, until, result)
                }
            }
        }
    }

    /** Called where a cancellation cannot reach, so one thrown here is the scheduler's own failure. */
    private suspend fun arm(alarm: ScheduledAlarm): AlarmScheduleResult = try {
        scheduler().schedule(alarm)
    } catch (exception: Exception) {
        log(exception)
        AlarmScheduleResult.Failed(AlarmFailure.PlatformError(exception.message))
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

                RingDeadline.Action.Snooze -> when (val snooze: SnoozeOutcome = snoozeLocked(id)) {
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
        try {
            onLimit(outcome)
        } catch (exception: Exception) {
            if (exception is CancellationException) currentCoroutineContext().ensureActive()
            log(exception)
        }
    }
}
