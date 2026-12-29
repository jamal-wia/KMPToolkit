package io.github.jamal_wia.kmptoolkit.scheduler.ringing.testing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmClockFallback
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmDelivery
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmNotification
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AlarmRinging
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingPresentation
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingPresentationResolver
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingSnooze
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingingProblem
import io.github.jamal_wia.kmptoolkit.scheduler.testing.RecordingAlarmScheduler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

/** Derived from the contract of [AlarmRinging] and [RingPresentationResolver]. */
@OptIn(ExperimentalCoroutinesApi::class)
class FakeAlarmRingingTest {

    private val nineMinutes: Long = 9.minutes.inWholeMilliseconds

    private val snoozable = RingPresentationResolver { alarm: ScheduledAlarm ->
        RingPresentation(title = alarm.notification.title, stopLabel = "Stop", snooze = RingSnooze("Snooze", 9.minutes))
    }
    private val stopOnly = RingPresentationResolver { RingPresentation(title = "Wake", stopLabel = "Stop") }

    private fun alarm(
        id: String = "wake",
        fireAt: Long = 100L,
        payload: Map<String, String> = emptyMap(),
    ): ScheduledAlarm = ScheduledAlarm(
        id = id,
        type = "wake-up",
        fireAtEpochMillis = fireAt,
        notification = AlarmNotification(title = "Up", body = "Now", channelId = "alarms"),
        payload = payload,
    )

    private val FakeAlarmRinging.ringingIds: List<String> get() = ringing.map { it.alarm.id }

    @Test
    fun aFiredAlarmRingsWithWhatTheResolverAnswered() = runTest {
        val ringing = FakeAlarmRinging(snoozable)
        ringing.fire(alarm())

        assertEquals(listOf("wake"), ringing.ringingIds)
        assertEquals("Up", ringing.ringing.single().presentation.title)
    }

    @Test
    fun theSameIdFiringTwiceIsOneRingInItsPlace() = runTest {
        val ringing = FakeAlarmRinging(snoozable)
        ringing.fire(alarm("a"))
        ringing.fire(alarm("b"))
        ringing.fire(alarm("a", fireAt = 200L))

        assertEquals(listOf("a", "b"), ringing.ringingIds)
        assertEquals(200L, ringing.ringing.first().alarm.fireAtEpochMillis)
    }

    @Test
    fun aRingIsNotChangedByLaterEditsOfTheCallersPayload() = runTest {
        val ringing = FakeAlarmRinging(snoozable)
        val payload: MutableMap<String, String> = mutableMapOf("k" to "v")
        ringing.fire(alarm(payload = payload))
        payload["k"] = "changed"

        assertEquals(mapOf("k" to "v"), ringing.ringing.single().alarm.payload)
    }

    @Test
    fun aThrowingResolverPropagatesAndChangesNothing() = runTest {
        var broken = false
        val ringing = FakeAlarmRinging({ if (broken) error("no texts") else snoozable.presentationFor(it) })
        ringing.fire(alarm("a"))
        ringing.snooze("a")
        ringing.fire(alarm("b"))
        broken = true

        assertFailsWith<IllegalStateException> { ringing.fire(alarm("c")) }
        assertFailsWith<IllegalStateException> { ringing.fireSnooze("a") }
        assertEquals(listOf("b"), ringing.ringingIds)
        assertEquals(setOf("a"), ringing.snoozed.keys)
    }

    @Test
    fun stopEndsOnlyThatRingAndIsANoOpOtherwise() = runTest {
        val ringing = FakeAlarmRinging(snoozable)
        ringing.fire(alarm("a"))
        ringing.fire(alarm("b"))

        ringing.stop("a")
        ringing.stop("unknown")

        assertEquals(listOf("b"), ringing.ringingIds)
        assertEquals(listOf("a", "unknown"), ringing.stopCalls)
    }

    @Test
    fun stopLeavesAPendingSnoozeAndTheArmedAlarm() = runTest {
        val scheduler = RecordingAlarmScheduler()
        scheduler.schedule(alarm())
        val ringing = FakeAlarmRinging(snoozable, scheduler)
        ringing.fire(alarm())
        ringing.snooze("wake")
        ringing.fire(alarm(fireAt = 500L))
        scheduler.schedule(alarm(fireAt = 900L)) // the app arms the next occurrence

        ringing.stop("wake")

        assertEquals(setOf("wake"), ringing.snoozed.keys)
        assertEquals(listOf(900L), scheduler.armed.map { it.fireAtEpochMillis })
    }

    @Test
    fun snoozeEndsTheRingAndArmsItAfterTheDuration() = runTest {
        val ringing = FakeAlarmRinging(snoozable, nowEpochMillis = { 1_000L })
        ringing.fire(alarm())

        assertTrue(ringing.snooze("wake"))

        assertEquals(emptyList(), ringing.ringing)
        assertEquals(1_000L + nineMinutes, ringing.snoozed.getValue("wake").fireAtEpochMillis)
    }

    @Test
    fun snoozeIsFalseWhenNotRinging() = runTest {
        val ringing = FakeAlarmRinging(snoozable)

        assertFalse(ringing.snooze("wake"))
        assertEquals(emptyMap(), ringing.snoozed)
        assertEquals(listOf("wake"), ringing.snoozeCalls)
    }

    @Test
    fun snoozeIsFalseAndTheAlarmKeepsRingingWhenNoneIsOffered() = runTest {
        val ringing = FakeAlarmRinging(stopOnly)
        ringing.fire(alarm())

        assertFalse(ringing.snooze("wake"))
        assertEquals(listOf("wake"), ringing.ringingIds)
        assertEquals(emptyMap(), ringing.snoozed)
    }

    @Test
    fun aRefusedSnoozeKeepsRinging() = runTest {
        val ringing = FakeAlarmRinging(snoozable)
        ringing.fire(alarm())
        ringing.refuseSnooze = true

        assertFalse(ringing.snooze("wake"))
        assertEquals(listOf("wake"), ringing.ringingIds)
        assertEquals(emptyMap(), ringing.snoozed)

        ringing.refuseSnooze = false
        assertTrue(ringing.snooze("wake"))
    }

    @Test
    fun theSnoozedRingKeepsTheAppsIdAndCarriesTheSnoozeTime() = runTest {
        val asked: MutableList<ScheduledAlarm> = mutableListOf()
        val ringing = FakeAlarmRinging({ asked += it; snoozable.presentationFor(it) })
        ringing.fire(alarm(payload = mapOf("k" to "v")))
        ringing.snooze("wake")

        assertTrue(ringing.fireSnooze("wake"))

        assertEquals("wake", asked.last().id)
        assertEquals(nineMinutes, asked.last().fireAtEpochMillis)
        assertEquals(mapOf("k" to "v"), asked.last().payload)
        assertEquals(listOf("wake"), ringing.ringingIds)
        assertEquals(emptyMap(), ringing.snoozed)
    }

    @Test
    fun fireSnoozeIsFalseWithoutAPendingSnooze() = runTest {
        val ringing = FakeAlarmRinging(snoozable)

        assertFalse(ringing.fireSnooze("wake"))
        assertEquals(emptyList(), ringing.ringing)
    }

    @Test
    fun theNextOccurrenceLeavesThePendingSnooze() = runTest {
        val ringing = FakeAlarmRinging(snoozable)
        ringing.fire(alarm())
        ringing.snooze("wake")

        ringing.fire(alarm(fireAt = 500L))

        assertEquals(setOf("wake"), ringing.snoozed.keys)
        assertEquals(listOf("wake"), ringing.ringingIds)
    }

    @Test
    fun cancelRemovesTheRingTheSnoozeAndTheArmedAlarmOfThatIdOnly() = runTest {
        val scheduler = RecordingAlarmScheduler()
        scheduler.schedule(alarm("a"))
        scheduler.schedule(alarm("b"))
        val ringing = FakeAlarmRinging(snoozable, scheduler)
        ringing.fire(alarm("a"))
        ringing.snooze("a")
        ringing.fire(alarm("a"))
        ringing.fire(alarm("b"))

        ringing.cancel("a")

        assertEquals(listOf("b"), ringing.ringingIds)
        assertEquals(emptyMap(), ringing.snoozed)
        assertEquals(listOf("b"), scheduler.armed.map { it.id })
        assertEquals(listOf("a"), ringing.cancelCalls)
    }

    @Test
    fun cancelOfAnUnknownIdAndWithoutASchedulerIsHarmless() = runTest {
        val ringing = FakeAlarmRinging(snoozable)

        ringing.cancel("nothing")

        assertEquals(listOf("nothing"), ringing.cancelCalls)
    }

    @Test
    fun aThrowingSchedulerEndsTheRingButLeavesThePendingSnooze() = runTest {
        val recording = RecordingAlarmScheduler()
        val failing: AlarmScheduler = object : AlarmScheduler by recording {
            override suspend fun cancel(id: String): Unit = error("refused")
        }
        val ringing = FakeAlarmRinging(snoozable, failing)
        ringing.fire(alarm())
        ringing.snooze("wake")
        ringing.fire(alarm(fireAt = 500L))

        assertFailsWith<IllegalStateException> { ringing.cancel("wake") }
        assertEquals(emptyList(), ringing.ringing)
        assertEquals(setOf("wake"), ringing.snoozed.keys)
    }

    @Test
    fun aCallerCancelledDuringCancelDoesNotLeaveTheAlarmRinging() = runTest {
        val gate: CompletableDeferred<Unit> = CompletableDeferred()
        val recording = RecordingAlarmScheduler()
        recording.schedule(alarm())
        val slow: AlarmScheduler = object : AlarmScheduler by recording {
            override suspend fun cancel(id: String) {
                gate.await()
                recording.cancel(id)
            }
        }
        val ringing = FakeAlarmRinging(snoozable, slow)
        ringing.fire(alarm())
        val caller: Job = launch { ringing.cancel("wake") }
        runCurrent()

        caller.cancel()
        gate.complete(Unit)
        caller.join()

        assertEquals(emptyList(), ringing.ringing)
        assertEquals(emptyList(), recording.armed)
    }

    @Test
    fun aSnoozeDuringACancelCannotBringTheAlarmBack() = runTest {
        val gate: CompletableDeferred<Unit> = CompletableDeferred()
        val recording = RecordingAlarmScheduler()
        val slow: AlarmScheduler = object : AlarmScheduler by recording {
            override suspend fun cancel(id: String): Unit = gate.await()
        }
        val ringing = FakeAlarmRinging(snoozable, slow)
        ringing.fire(alarm())
        val cancel: Job = launch { ringing.cancel("wake") }
        var snoozed = true
        val snooze: Job = launch { snoozed = ringing.snooze("wake") }
        runCurrent()

        gate.complete(Unit)
        cancel.join()
        snooze.join()

        assertFalse(snoozed)
        assertEquals(emptyMap(), ringing.snoozed)
    }

    @Test
    fun isRingingFollowsItsOwnIdWithoutRepeats() = runTest {
        val ringing = FakeAlarmRinging(snoozable)
        val seen: MutableList<Boolean> = mutableListOf()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { ringing.isRinging("wake").toList(seen) }

        ringing.fire(alarm("other"))
        ringing.fire(alarm())
        ringing.fire(alarm(fireAt = 200L))
        ringing.snooze("wake")
        ringing.fireSnooze("wake")
        ringing.cancel("wake")
        ringing.stop("other")

        assertEquals(listOf(false, true, false, true, false), seen)
    }

    @Test
    fun readinessReportsTheScriptedProblemsAndAnAlarmStillRings() = runTest {
        val ringing = FakeAlarmRinging(snoozable)
        assertEquals(emptySet(), ringing.readiness())

        ringing.problems = setOf(RingingProblem.NotificationsOff, RingingProblem.ExactAlarmAccess)
        ringing.fire(alarm())

        assertEquals(setOf(RingingProblem.NotificationsOff, RingingProblem.ExactAlarmAccess), ringing.readiness())
        assertEquals(listOf("wake"), ringing.ringingIds)
    }

    @Test
    fun aSnoozeIsAnAlarmClockWhateverTheAlarmWas() = runTest {
        val ringing = FakeAlarmRinging(snoozable)
        val strict = AlarmDelivery.AlarmClock(AlarmClockFallback.Fail)
        ringing.fire(alarm("standard"))
        ringing.fire(alarm("clock").copy(delivery = strict))

        ringing.snooze("standard")
        ringing.snooze("clock")

        assertEquals(AlarmDelivery.AlarmClock(), ringing.snoozed.getValue("standard").delivery)
        assertEquals(strict, ringing.snoozed.getValue("clock").delivery)
    }

    @Test
    fun aSecondSnoozeOfAnIdReplacesThePendingOne() = runTest {
        var now = 0L
        val ringing = FakeAlarmRinging(snoozable, nowEpochMillis = { now })
        ringing.fire(alarm())
        ringing.snooze("wake")
        ringing.fire(alarm(fireAt = 500L))
        now = 1_000L

        assertTrue(ringing.snooze("wake"))

        assertEquals(listOf(1_000L + nineMinutes), ringing.snoozed.values.map { it.fireAtEpochMillis })
    }

    @Test
    fun aCancelWhileTheResolverRunsWins() = runTest {
        var cancelDuringResolution = false
        var ringing: FakeAlarmRinging? = null
        val seen: MutableList<Boolean> = mutableListOf()
        ringing = FakeAlarmRinging({
            if (cancelDuringResolution) launch(start = CoroutineStart.UNDISPATCHED) { ringing!!.cancel(it.id) }
            snoozable.presentationFor(it)
        })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { ringing.isRinging("wake").toList(seen) }
        ringing.fire(alarm())
        ringing.snooze("wake")
        cancelDuringResolution = true

        assertFalse(ringing.fireSnooze("wake"))
        ringing.fire(alarm())

        assertEquals(emptyList(), ringing.ringing)
        assertEquals(emptyMap(), ringing.snoozed)
        assertEquals(listOf(false, true, false), seen)
    }

    @Test
    fun aStopWhileTheResolverRunsIsANoOpAndTheAlarmRings() = runTest {
        var ringing: FakeAlarmRinging? = null
        ringing = FakeAlarmRinging({
            launch(start = CoroutineStart.UNDISPATCHED) { ringing!!.stop(it.id) }
            snoozable.presentationFor(it)
        })

        ringing.fire(alarm())

        assertEquals(listOf("wake"), ringing.stopCalls)
        assertEquals(listOf("wake"), ringing.ringingIds)
    }

    @Test
    fun nothingIsLostUnderParallelUse() = runTest {
        val ringing = FakeAlarmRinging(snoozable)
        val ids: List<String> = List(500) { "alarm-$it" }

        withContext(Dispatchers.Default) {
            ids.forEach { id ->
                launch {
                    ringing.fire(alarm(id))
                    ringing.snooze(id)
                    ringing.fireSnooze(id)
                    ringing.stop(id)
                }
            }
        }

        assertEquals(emptyList(), ringing.ringing)
        assertEquals(emptyMap(), ringing.snoozed)
        assertEquals(ids.toSet(), ringing.snoozeCalls.toSet())
        assertEquals(ids.size, ringing.stopCalls.size)
    }

    @Test
    fun laterEditsOfTheScriptedProblemsDoNotReachTheFake() = runTest {
        val ringing = FakeAlarmRinging(snoozable)
        val problems: MutableSet<RingingProblem> = mutableSetOf(RingingProblem.NotificationsOff)
        ringing.problems = problems
        problems.clear()

        assertEquals(setOf(RingingProblem.NotificationsOff), ringing.readiness())
    }

    @Test
    fun clearRecordingsKeepsWhatRingsAndIsSnoozed() = runTest {
        val ringing = FakeAlarmRinging(snoozable)
        ringing.fire(alarm("a"))
        ringing.snooze("a")
        ringing.fire(alarm("b"))
        ringing.stop("x")
        ringing.cancel("y")

        ringing.clearRecordings()

        assertEquals(emptyList(), ringing.stopCalls)
        assertEquals(emptyList(), ringing.snoozeCalls)
        assertEquals(emptyList(), ringing.cancelCalls)
        assertEquals(listOf("b"), ringing.ringingIds)
        assertEquals(setOf("a"), ringing.snoozed.keys)
    }
}
