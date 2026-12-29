package io.github.jamal_wia.kmptoolkit.scheduler.ringing.testing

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
 * It arms no alarm itself. A snooze is kept in [snoozed] and is not passed to [scheduler].
 * There is no time limit of a ring, and no platform options are acted on.
 *
 * It may be used from several coroutines at once.
 *
 * @param presentation asked by [fire] and [fireSnooze], as the real ringing asks it when an alarm
 *   fires; its [RingPresentation.snooze] decides whether the ring can be snoozed.
 * @param scheduler the scheduler the app under test arms alarms with, typically a
 *   `RecordingAlarmScheduler`: [cancel] then removes the armed alarm from it, as the real ringing
 *   does. Null if the test does not look at armed alarms.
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

    private val mutex: Mutex = Mutex()
    private val state: MutableStateFlow<State> = MutableStateFlow(State())

    /** Makes [snooze] answer `false` and keep the alarm ringing, as when the snooze cannot be armed. */
    public var refuseSnooze: Boolean = false

    /** What [readiness] answers. */
    public var problems: Set<RingingProblem> = emptySet()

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
     * changes nothing.
     */
    public suspend fun fire(alarm: ScheduledAlarm) {
        mutex.withLock {
            // A copy: the caller may reuse and edit its payload map afterwards.
            val ring: FakeRing = ringOf(alarm.copy(payload = alarm.payload.toMap()))
            state.update { it.started(ring) }
        }
    }

    /**
     * Rings the pending snooze of [id], as if its time had come.
     *
     * @return `false` if [id] has no pending snooze.
     */
    public suspend fun fireSnooze(id: String): Boolean = mutex.withLock {
        val alarm: ScheduledAlarm = state.value.snoozed[id] ?: return@withLock false
        val ring: FakeRing = ringOf(alarm)
        state.update { it.started(ring).copy(snoozed = it.snoozed - id) }
        true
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
            )
            state.update { it.ended(id).copy(snoozed = it.snoozed + (id to alarm)) }
            true
        }
    }

    override suspend fun cancel(id: String) {
        state.update { it.copy(cancelCalls = it.cancelCalls + id) }
        mutex.withLock {
            // One step, and the ring ends even if the scheduler throws, as in the real ringing.
            withContext(NonCancellable) {
                try {
                    scheduler?.cancel(id)
                } finally {
                    state.update { it.ended(id).copy(snoozed = it.snoozed - id) }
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

    private fun ringOf(alarm: ScheduledAlarm): FakeRing = FakeRing(alarm, presentation.presentationFor(alarm))
}
