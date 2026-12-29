package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmFailure
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduleResult
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
 * one answers what it did, decided under the lock, so two callers never both end one ring. What has to
 * follow a change (a notification, an event) runs under the same lock, through [transition] or the
 * callbacks, so that the next change of the same id cannot get in between.
 *
 * @param timers runs the ring limits. It must live as long as the core, with a `SupervisorJob`: once
 *   it is cancelled no limit runs again, and nothing says so.
 * @param onLimit told what a passed limit did, under the lock: it must be quick and must not call back.
 *   What it throws is logged.
 * @param log takes what consumer code threw where there is no caller to hand it to.
 */
internal class RingCore(
    private val scheduler: () -> AlarmScheduler,
    private val snoozeIds: SnoozeIds,
    private val timers: CoroutineScope,
    private val now: () -> Long,
    private val onLimit: (LimitOutcome) -> Unit,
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
     * propagates and changes nothing. A [cancel] that lands meanwhile wins, and so does one [dropped]
     * knows of, which cancelled the alarm before this call. [then] runs under the lock.
     */
    suspend fun start(
        fired: ScheduledAlarm,
        presentation: (ScheduledAlarm) -> RingPresentation,
        behaviour: (RingPresentation) -> RingBehaviour,
        resumed: Boolean = false,
        dropped: () -> Boolean = { false },
        then: (StartOutcome) -> Unit = {},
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
                val gone: Boolean = pending.cancelled || dropped() || (resumed && isAnswered(alarm))
                val outcome: StartOutcome = if (gone) StartOutcome.Cancelled else add(ring)
                then(outcome)
                outcome
            }
        } finally {
            withContext(NonCancellable) { mutex.withLock { starting -= pending } }
        }
    }

    /** The core while it is locked: several steps that no other change can get in between. */
    inner class Transition {

        /** The rings now, oldest first. */
        val rings: List<Ring> get() = state.value.rings

        fun ring(id: String): Ring? = state.value.find(id)

        /** Whether [id] rings, but not the [occurrence] asked about; null asks about any. */
        fun ringsAnother(id: String, occurrence: Long?): Boolean =
            occurrence != null && ring(id)?.let { it.alarm.fireAtEpochMillis != occurrence } == true

        /**
         * Ends the ring of [id] and returns it, or null if it was not ringing. Either way a ring of it is
         * not resumed afterwards: the one of [occurrence], a fire time, or any for null. Another
         * occurrence than [occurrence] keeps ringing.
         */
        fun stop(id: String, occurrence: Long? = null): Ring? {
            val another: Boolean = ringsAnother(id, occurrence)
            answered.update { it + (id to occurrence) }
            return if (another) null else end(id)
        }

        /** Gives the ring of [id] another limit, counted from now; the same limit keeps running. */
        fun limit(id: String, deadline: RingDeadline?) {
            val ring: Ring = ring(id) ?: return
            if (ring.behaviour.deadline == deadline) return
            change { it.started(ring.copy(behaviour = ring.behaviour.copy(deadline = deadline))) }
            limits.remove(id)?.cancel()
            deadline?.let { startLimit(id, it) }
        }

        /**
         * Once begun it is finished, whatever happens to the caller: a snooze must not end up both armed
         * and ringing. What the scheduler throws is a [SnoozeOutcome.Refused]. Another occurrence than
         * [occurrence] is [SnoozeOutcome.NotRinging] and keeps ringing.
         */
        suspend fun snooze(id: String, occurrence: Long? = null): SnoozeOutcome {
            if (!ringsAnother(id, occurrence)) return snoozeLocked(id)
            answered.update { it + (id to occurrence) }
            return SnoozeOutcome.NotRinging
        }

        /**
         * Snoozes a ring this process does not hold: its notification outlived the process that posted
         * it. If the id rings after all, that ring is snoozed, unless it is another occurrence.
         */
        suspend fun snoozeDetached(fired: ScheduledAlarm, presentation: RingPresentation): SnoozeOutcome {
            val alarm: ScheduledAlarm = snoozeIds.originalOf(fired)
            if (ringsAnother(alarm.id, alarm.fireAtEpochMillis)) return SnoozeOutcome.NotRinging
            return snoozeRing(ring(alarm.id) ?: Ring(alarm, presentation))
        }
    }

    /** Runs [block] with the core locked. It must not ask the app anything or wait for the listener. */
    suspend fun <T> transition(block: suspend Transition.() -> T): T = mutex.withLock { Transition().block() }

    suspend fun stop(id: String, occurrence: Long? = null): Ring? = transition { stop(id, occurrence) }

    suspend fun limit(id: String, deadline: RingDeadline?): Unit = transition { limit(id, deadline) }

    suspend fun snooze(id: String): SnoozeOutcome = transition { snooze(id) }

    /**
     * Removes the alarm, its snooze and its ring, and returns the ring it ended. The ring ends even if
     * the scheduler throws. [then] runs under the lock, also when it does.
     */
    suspend fun cancel(id: String, then: (Ring?) -> Unit = {}): Ring? = mutex.withLock {
        starting.filter { it.id == id }.forEach { it.cancelled = true }
        answered.update { it + (id to null) }
        var ended: Ring? = null
        // One step: a cancellation must not leave the snooze armed or the alarm ringing.
        withContext(NonCancellable) {
            try {
                scheduler().cancelAll(listOf(id, snoozeIds.snoozeId(id)))
            } finally {
                ended = end(id)
                then(ended)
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
        mutex.withLock {
            if (limits[id] !== self) return
            // Out of the map first: ending the ring must not cancel the job that is ending it.
            limits.remove(id)
            val ring: Ring = state.value.find(id) ?: return
            val outcome: LimitOutcome = when (limit.action) {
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
            tellLimit(outcome)
        }
    }

    private fun tellLimit(outcome: LimitOutcome) {
        try {
            onLimit(outcome)
        } catch (exception: Exception) {
            log(exception)
        }
    }
}
