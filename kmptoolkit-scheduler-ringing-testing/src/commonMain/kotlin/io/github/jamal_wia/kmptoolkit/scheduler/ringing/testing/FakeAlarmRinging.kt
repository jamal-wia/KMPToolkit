package io.github.jamal_wia.kmptoolkit.scheduler.ringing.testing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmDelivery
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AlarmRinging
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingPresentation
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingPresentationResolver
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingSnooze
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingingProblem
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One alarm a [FakeAlarmRinging] rings now.
 *
 * @param alarm the alarm under the app's own id; for a snoozed ring,
 *   [ScheduledAlarm.fireAtEpochMillis] is the time of the snooze.
 * @param presentation what the resolver answered when it fired.
 */
public data class FakeRing(
    val alarm: ScheduledAlarm,
    val presentation: RingPresentation,
)

/**
 * An in-memory [AlarmRinging] for tests: it makes no sound, rings only when the test says so
 * ([fire], [fireSnooze]) and records what it was asked.
 *
 * ```kotlin
 * val ringing = FakeAlarmRinging(presentation = myPresentations)
 * ringing.fire(wakeUp)
 *
 * viewModel.onSnoozeClick("wake-up")
 *
 * assertEquals(listOf("wake-up"), ringing.snoozeCalls)
 * assertTrue("wake-up" in ringing.snoozed)
 * ```
 *
 * A device that misbehaves is scripted: [refuseSnooze] for a snooze that cannot be armed, [problems]
 * for what [readiness] reports. The problems change nothing else: an alarm still rings.
 *
 * It arms no alarm itself. A snooze is kept in [snoozed] and is not passed to [scheduler], so **a
 * scheduler scripted to fail does not refuse a snooze; set [refuseSnooze] as well.**
 * There is no time limit of a ring, and no platform options are acted on.
 *
 * It may be used from several coroutines at once. A [scheduler] passed to it, and the
 * [presentation] resolver, must themselves be safe for the way the test uses them;
 * `RecordingAlarmScheduler` is not thread-safe.
 *
 * @param presentation asked by [fire] and [fireSnooze], that is when an alarm fires, as on Android;
 *   its [RingPresentation.snooze] decides whether the ring can be snoozed. iOS asks when the alarm is
 *   scheduled, so there a later change of language or settings does not reach the alarm: do not rely
 *   on such a change in a test of shared code.
 * @param scheduler the scheduler the app under test arms alarms with, typically a
 *   `RecordingAlarmScheduler`: [cancel] then removes the armed alarm from it, as the real ringing
 *   does. Null if the test does not look at armed alarms. Assert on its `armed`, not `cancelledIds`:
 *   the real ringing also cancels a snooze id of its own, through `cancelAll`.
 * @param nowEpochMillis the current time, from which a snooze counts. No real clock is read.
 */
public class FakeAlarmRinging(
    private val presentation: RingPresentationResolver,
    private val scheduler: AlarmScheduler? = null,
    private val nowEpochMillis: () -> Long = { 0L },
) : AlarmRinging {

    private data class State(
        val ringing: List<FakeRing> = emptyList(),
        val snoozed: Map<String, ScheduledAlarm> = emptyMap(),
        val stopCalls: List<String> = emptyList(),
        val snoozeCalls: List<String> = emptyList(),
        val cancelCalls: List<String> = emptyList(),
    ) {
        fun find(id: String): FakeRing? = ringing.firstOrNull { it.alarm.id == id }

        /** An id that already rings stays one ring, in its place. */
        fun started(ring: FakeRing): State = copy(
            ringing = if (find(ring.alarm.id) == null) ringing + ring
            else ringing.map { if (it.alarm.id == ring.alarm.id) ring else it },
        )

        fun ended(id: String): State = copy(ringing = ringing.filterNot { it.alarm.id == id })
    }

    /** An alarm whose resolver is still running. */
    private class Firing(val id: String) {
        var cancelled: Boolean = false
    }

    private val mutex: Mutex = Mutex()
    private val firing: MutableSet<Firing> = mutableSetOf() // guarded by mutex
    private val state: MutableStateFlow<State> = MutableStateFlow(State())
    private val refusing: MutableStateFlow<Boolean> = MutableStateFlow(false)
    private val scriptedProblems: MutableStateFlow<Set<RingingProblem>> = MutableStateFlow(emptySet())

    /** Makes [snooze] answer `false` and keep the alarm ringing, as when the snooze cannot be armed. */
    public var refuseSnooze: Boolean
        get() = refusing.value
        set(value) {
            refusing.value = value
        }

    /** What [readiness] answers. */
    public var problems: Set<RingingProblem>
        get() = scriptedProblems.value
        set(value) {
            scriptedProblems.value = value.toSet()
        }

    /** The alarms ringing now, the one that started first first. A snapshot. */
    public val ringing: List<FakeRing> get() = state.value.ringing

    /**
     * The pending snoozes by the app's id, each with the time it rings at as its
     * [ScheduledAlarm.fireAtEpochMillis]. A snapshot.
     */
    public val snoozed: Map<String, ScheduledAlarm> get() = state.value.snoozed

    /** Every id passed to [stop], oldest first, whether it rang or not. A snapshot. */
    public val stopCalls: List<String> get() = state.value.stopCalls

    /** Every id passed to [snooze], oldest first, whatever it answered. A snapshot. */
    public val snoozeCalls: List<String> get() = state.value.snoozeCalls

    /** Every id passed to [cancel], oldest first. A snapshot. */
    public val cancelCalls: List<String> get() = state.value.cancelCalls

    /**
     * Rings [alarm], as if its time had come. An id that rings stays one ring, with the new alarm and
     * presentation. A pending snooze of the id stays pending. What the resolver throws propagates and
     * changes nothing. A [cancel] of the id that lands while the resolver runs wins: nothing rings.
     *
     * The alarm stays armed on [scheduler], although a real alarm is gone once it has fired. So to
     * assert that your code armed the next occurrence, look at the scheduler's `scheduleCalls` or at
     * the new fire time, not at whether the id is in `armed`.
     */
    public suspend fun fire(alarm: ScheduledAlarm) {
        // A copy: the caller may reuse and edit its payload map afterwards.
        start(alarm.copy(payload = alarm.payload.toMap())) { it }
    }

    /**
     * Rings the pending snooze of [id], as if its time had come.
     *
     * @return `false` if [id] has no pending snooze, or was cancelled while the resolver ran.
     */
    public suspend fun fireSnooze(id: String): Boolean {
        val alarm: ScheduledAlarm = state.value.snoozed[id] ?: return false
        // A snooze armed again meanwhile is another one and stays pending.
        return start(alarm) { if (it.snoozed[id] == alarm) it.copy(snoozed = it.snoozed - id) else it }
    }

    /** The resolver is consumer code and runs outside the lock, as in the real ringing. */
    private suspend fun start(alarm: ScheduledAlarm, delivered: (State) -> State): Boolean {
        val pending = Firing(alarm.id)
        mutex.withLock { firing += pending }
        try {
            val ring = FakeRing(alarm, presentation.presentationFor(alarm))
            return mutex.withLock {
                if (!pending.cancelled) state.update { delivered(it.started(ring)) }
                !pending.cancelled
            }
        } finally {
            withContext(NonCancellable) { mutex.withLock { firing -= pending } }
        }
    }

    override suspend fun stop(id: String) {
        state.update { it.copy(stopCalls = it.stopCalls + id) }
        mutex.withLock { state.update { it.ended(id) } }
    }

    override suspend fun snooze(id: String): Boolean {
        state.update { it.copy(snoozeCalls = it.snoozeCalls + id) }
        return mutex.withLock {
            val ring: FakeRing = state.value.find(id) ?: return@withLock false
            val snooze: RingSnooze = ring.presentation.snooze ?: return@withLock false
            if (refuseSnooze) return@withLock false
            val alarm: ScheduledAlarm = ring.alarm.copy(
                fireAtEpochMillis = nowEpochMillis() + snooze.duration.inWholeMilliseconds,
                // A snooze is an alarm clock, whatever the alarm was.
                delivery = ring.alarm.delivery as? AlarmDelivery.AlarmClock ?: AlarmDelivery.AlarmClock(),
            )
            state.update { it.ended(id).copy(snoozed = it.snoozed + (id to alarm)) }
            true
        }
    }

    override suspend fun cancel(id: String) {
        state.update { it.copy(cancelCalls = it.cancelCalls + id) }
        mutex.withLock {
            firing.filter { it.id == id }.forEach { it.cancelled = true }
            // One step. As in the real ringing, the ring ends even if the scheduler throws, but a
            // pending snooze is then still armed and may ring later.
            withContext(NonCancellable) {
                try {
                    scheduler?.cancel(id)
                    state.update { it.copy(snoozed = it.snoozed - id) }
                } finally {
                    state.update { it.ended(id) }
                }
            }
        }
    }

    override fun isRinging(id: String): Flow<Boolean> =
        state.map { it.find(id) != null }.distinctUntilChanged()

    override suspend fun readiness(): Set<RingingProblem> = problems.toSet()

    /** Drops the recorded calls; what rings, the snoozes and the scripted problems are left alone. */
    public fun clearRecordings() {
        state.update { it.copy(stopCalls = emptyList(), snoozeCalls = emptyList(), cancelCalls = emptyList()) }
    }
}
