package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmFailure
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduleResult
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import io.github.jamal_wia.kmptoolkit.scheduler.testing.RecordingAlarmScheduler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class RingCoreTest {

    private val recording = RecordingAlarmScheduler()
    private val outcomes: MutableList<LimitOutcome> = mutableListOf()
    private val logged: MutableList<Exception> = mutableListOf()

    private fun TestScope.core(scheduler: AlarmScheduler = recording): RingCore = RingCore(
        scheduler = { scheduler },
        snoozeIds = SnoozeIds(),
        timers = backgroundScope,
        now = { currentTime },
        onLimit = { outcomes += it },
        log = { logged += it },
    )

    private suspend fun RingCore.fire(
        fired: ScheduledAlarm,
        snooze: Duration? = 5.minutes,
        limit: RingDeadline? = null,
    ): StartOutcome = start(fired, { presentation(snooze) }, { RingBehaviour(deadline = limit) })

    private fun RingCore.ids(): List<String> = ringing.value.rings.map { it.id }

    private fun refuse() {
        recording.resultFor = { AlarmScheduleResult.Failed(AlarmFailure.PlatformError("cap")) }
    }

    @Test
    fun snoozeArmsItsOwnIdAndEndsTheRing() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"))
        advanceTimeBy(7.seconds)

        val outcome: SnoozeOutcome = core.snooze("a")

        assertEquals(7_000L + 300_000L, assertIs<SnoozeOutcome.Armed>(outcome).untilEpochMillis)
        assertEquals(listOf("a#snooze"), recording.armed.map { it.id })
        assertEquals(emptyList(), core.ids())
    }

    @Test
    fun aFiredSnoozeRingsUnderTheAlarmId() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"))
        core.snooze("a")

        core.fire(recording.armed.single())

        assertEquals(listOf("a"), core.ids())
        assertEquals(mapOf("k" to "v"), core.ringing.value.rings.single().alarm.payload)
    }

    @Test
    fun aRefusedSnoozeKeepsRinging() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"))
        refuse()

        assertIs<SnoozeOutcome.Refused>(core.snooze("a"))
        assertEquals(listOf("a"), core.ids())
    }

    @Test
    fun aThrowingSchedulerKeepsRingingAndTheCoreUsable() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"))
        recording.resultFor = { throw IllegalStateException("resolver") }

        assertIs<SnoozeOutcome.Refused>(core.snooze("a"))
        assertEquals("resolver", logged.single().message)
        assertEquals(listOf("a"), core.ids())
        core.stop("a")
        assertEquals(emptyList(), core.ids())
    }

    @Test
    fun snoozeOfWhatDoesNotRingOrOffersNoneArmsNothing() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"), snooze = null)

        assertEquals(SnoozeOutcome.NotOffered, core.snooze("a"))
        assertEquals(SnoozeOutcome.NotRinging, core.snooze("b"))
        assertEquals(emptyList(), recording.scheduleCalls)
        assertEquals(listOf("a"), core.ids())
    }

    @Test
    fun stopLeavesAPendingSnoozeAndCancelRemovesBothIds() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"))
        core.snooze("a")
        recording.schedule(alarm("a"))

        core.stop("a")
        assertEquals(setOf("a", "a#snooze"), recording.armed.map { it.id }.toSet())

        core.cancel("a")
        assertEquals(emptyList(), recording.armed)
    }

    @Test
    fun cancelEndsTheRing() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"))
        core.fire(alarm("b"))

        core.cancel("a")

        assertEquals(listOf("b"), core.ids())
        assertEquals(listOf("a", "a#snooze"), recording.cancelledIds)
    }

    @Test
    fun cancelDuringASnoozeInFlightAlsoRemovesThatSnooze() = runTest {
        val gate = CompletableDeferred<Unit>()
        val core: RingCore = core(Gated(recording, gate))
        core.fire(alarm("a"))
        launch(start = CoroutineStart.UNDISPATCHED) { core.snooze("a") }
        val cancel = launch(start = CoroutineStart.UNDISPATCHED) { core.cancel("a") }

        gate.complete(Unit)
        cancel.join()

        assertEquals(emptyList(), recording.armed)
        assertEquals(emptyList(), core.ids())
    }

    @Test
    fun anAlarmFiringDuringItsSnoozeRingsAfterwards() = runTest {
        val gate = CompletableDeferred<Unit>()
        val core: RingCore = core(Gated(recording, gate))
        core.fire(alarm("a"))
        launch(start = CoroutineStart.UNDISPATCHED) { core.snooze("a") }
        val fire = launch(start = CoroutineStart.UNDISPATCHED) { core.fire(alarm("a")) }

        gate.complete(Unit)
        fire.join()

        assertEquals(listOf("a"), core.ids())
    }

    @Test
    fun aCallerCancelledDuringASnoozeStillGetsItFinished() = runTest {
        val gate = CompletableDeferred<Unit>()
        // Arms and then honours a cancellation, as a scheduler that switches dispatchers does.
        val core: RingCore = core(Gated(recording, gate, afterArming = { currentCoroutineContext().ensureActive() }))
        core.fire(alarm("a"))
        val snooze = launch(start = CoroutineStart.UNDISPATCHED) { core.snooze("a") }

        snooze.cancel()
        gate.complete(Unit)
        snooze.join()

        assertEquals(emptyList(), core.ids())
        assertEquals(listOf("a#snooze"), recording.armed.map { it.id })
    }

    @Test
    fun aCallerCancelledWhileWaitingItsTurnSnoozesNothing() = runTest {
        val gate = CompletableDeferred<Unit>()
        val core: RingCore = core(Gated(recording, gate))
        core.fire(alarm("a"))
        core.fire(alarm("b"))
        launch(start = CoroutineStart.UNDISPATCHED) { core.snooze("a") }
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { core.snooze("b") }

        waiting.cancel()
        gate.complete(Unit)
        waiting.join()
        runCurrent()

        assertEquals(listOf("b"), core.ids())
        assertEquals(listOf("a#snooze"), recording.armed.map { it.id })
    }

    @Test
    fun theSnoozeAnsweredCanBeScheduledAgainAndRingsAsTheSameAlarm() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"))
        val outcome: SnoozeOutcome.Armed = assertIs<SnoozeOutcome.Armed>(core.snooze("a"))
        assertEquals("a", outcome.ring.id)
        assertEquals(recording.armed.single(), outcome.alarm)
        recording.clear()

        recording.schedule(outcome.alarm)
        core.fire(recording.armed.single())

        assertEquals(listOf("a"), core.ids())
    }

    @Test
    fun ofTwoStopsAtOnceOneGetsTheRing() = runTest {
        val gate = CompletableDeferred<Unit>()
        val core: RingCore = core(Gated(recording, gate))
        core.fire(alarm("a"))
        core.fire(alarm("b"))
        launch(start = CoroutineStart.UNDISPATCHED) { core.snooze("b") }
        val first = async(start = CoroutineStart.UNDISPATCHED) { core.stop("a") }
        val second = async(start = CoroutineStart.UNDISPATCHED) { core.stop("a") }

        gate.complete(Unit)

        assertEquals(listOf("a"), listOfNotNull(first.await(), second.await()).map { it.id })
    }

    @Test
    fun startAndCancelSayWhatTheyDid() = runTest {
        val core: RingCore = core()

        assertIs<StartOutcome.Started>(core.fire(alarm("a")))
        assertIs<StartOutcome.Updated>(core.fire(alarm("a")))
        assertEquals("a", core.cancel("a")?.id)
        assertNull(core.cancel("a"))
    }

    @Test
    fun aCancelWhileThePresentationIsResolvedWins() = runTest {
        val core: RingCore = core()

        val outcome: StartOutcome = core.start(
            alarm("a"),
            {
                launch(start = CoroutineStart.UNDISPATCHED) { core.cancel("a") }
                presentation()
            },
            { RingBehaviour() },
        )

        assertEquals(StartOutcome.Cancelled, outcome)
        assertEquals(emptyList(), core.ids())
        assertIs<StartOutcome.Started>(core.fire(alarm("a")))
    }

    @Test
    fun aStopWhileARingIsBeingResumedWins() = runTest {
        val core: RingCore = core()

        val outcome: StartOutcome = core.start(
            alarm("a"),
            {
                launch(start = CoroutineStart.UNDISPATCHED) { core.stop("a") }
                presentation()
            },
            { RingBehaviour() },
            resumed = true,
        )

        assertEquals(StartOutcome.Cancelled, outcome)
        assertIs<StartOutcome.Started>(core.fire(alarm("a")), "a firing is never held against an old answer")
    }

    @Test
    fun anAnswerToOneOccurrenceDoesNotDropAnother() = runTest {
        val core: RingCore = core()
        core.stop("a", occurrence = 1_000L)

        val old = core.start(alarm("a"), { presentation() }, { RingBehaviour() }, resumed = true)
        val later = core.start(alarm("a", fireAt = 2_000L), { presentation() }, { RingBehaviour() }, resumed = true)

        assertEquals(StartOutcome.Cancelled, old)
        assertIs<StartOutcome.Started>(later)
    }

    @Test
    fun cancelEndsTheRingEvenWhenTheSchedulerThrows() = runTest {
        val broken = object : AlarmScheduler by recording {
            override suspend fun cancelAll(ids: Collection<String>) = error("broken")
        }
        val core: RingCore = core(broken)
        core.fire(alarm("a"))

        assertFailsWith<IllegalStateException> { core.cancel("a") }

        assertEquals(emptyList(), core.ids())
    }

    @Test
    fun aRepeatedDeliveryKeepsTheRunningLimitInTheRingToo() = runTest {
        val core: RingCore = core()
        val limit = RingDeadline(1.minutes, RingDeadline.Action.Stop)
        core.fire(alarm("a"), limit = limit)

        core.fire(alarm("a"), limit = RingDeadline(5.minutes, RingDeadline.Action.Snooze))

        assertEquals(limit, core.ringing.value.rings.single().behaviour.deadline)
        advanceTimeBy(1.minutes + 1.seconds)
        assertEquals(emptyList(), core.ids())
        assertEquals(emptyList(), recording.scheduleCalls)
    }

    @Test
    fun aNewOccurrenceBringsItsOwnLimit() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"), limit = RingDeadline(10.minutes, RingDeadline.Action.Stop))
        advanceTimeBy(9.minutes)

        core.fire(alarm("a", fireAt = 2_000L), limit = RingDeadline(10.minutes, RingDeadline.Action.Stop))
        advanceTimeBy(9.minutes)
        assertEquals(listOf("a"), core.ids())
        advanceTimeBy(2.minutes)

        assertEquals(emptyList(), core.ids())
        assertEquals(1, outcomes.size)
    }

    @Test
    fun aNewOccurrenceWithoutALimitDropsTheOldOne() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"), limit = RingDeadline(1.minutes, RingDeadline.Action.Stop))

        core.fire(alarm("a", fireAt = 2_000L))
        advanceTimeBy(60.minutes)

        assertEquals(listOf("a"), core.ids())
        assertTrue(outcomes.isEmpty())
    }

    @Test
    fun eachRingHasItsOwnLimit() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"), limit = RingDeadline(2.minutes, RingDeadline.Action.Stop))
        core.fire(alarm("b"), limit = RingDeadline(1.minutes, RingDeadline.Action.Stop))

        advanceTimeBy(1.minutes + 1.seconds)
        assertEquals(listOf("a"), core.ids())
        advanceTimeBy(1.minutes)

        assertEquals(emptyList(), core.ids())
        assertEquals(listOf("b", "a"), outcomes.map { it.ring.id })
    }

    @Test
    fun aThrowingLimitListenerIsLoggedAndLeavesTheOtherLimits() = runTest {
        // A plain Job: without the guard one failure would cancel every limit.
        val core = RingCore(
            scheduler = { recording },
            snoozeIds = SnoozeIds(),
            timers = CoroutineScope(backgroundScope.coroutineContext + Job()),
            now = { currentTime },
            onLimit = { error("listener ${it.ring.id}") },
            log = { logged += it },
        )
        core.fire(alarm("a"), limit = RingDeadline(1.minutes, RingDeadline.Action.Stop))
        core.fire(alarm("b"), limit = RingDeadline(2.minutes, RingDeadline.Action.Stop))

        advanceTimeBy(3.minutes)

        assertEquals(emptyList(), core.ids())
        assertEquals(listOf("listener a", "listener b"), logged.map { it.message })
    }

    @Test
    fun aThrowingResolverChangesNothing() = runTest {
        val core: RingCore = core()

        assertFailsWith<IllegalStateException> { core.start(alarm("a"), { error("no text") }, { RingBehaviour() }) }

        assertEquals(emptyList(), core.ids())
    }

    @Test
    fun isRingingFollowsTheRing() = runTest {
        val core: RingCore = core()

        assertEquals(false, core.isRinging("a").first())
        core.fire(alarm("a"))
        assertEquals(true, core.isRinging("a").first())
        core.stop("a")
        assertEquals(false, core.isRinging("a").first())
    }

    @Test
    fun withoutALimitItRingsUntilStopped() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"))

        advanceTimeBy((100 * 24 * 60).minutes)

        assertEquals(listOf("a"), core.ids())
    }

    @Test
    fun aStopLimitEndsTheRingExactlyThen() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"), limit = RingDeadline(1.minutes, RingDeadline.Action.Stop))

        advanceTimeBy(1.minutes)
        assertEquals(listOf("a"), core.ids())
        runCurrent()

        assertEquals(emptyList(), core.ids())
        assertIs<LimitOutcome.Stopped>(outcomes.single())
        assertEquals(emptyList(), recording.scheduleCalls)
    }

    @Test
    fun aSnoozeLimitSnoozes() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"), limit = RingDeadline(1.minutes, RingDeadline.Action.Snooze))

        advanceTimeBy(2.minutes)

        assertEquals(emptyList(), core.ids())
        assertEquals(listOf("a#snooze"), recording.armed.map { it.id })
        assertEquals(360_000L, assertIs<LimitOutcome.Snoozed>(outcomes.single()).snooze.untilEpochMillis)
    }

    @Test
    fun aSnoozeLimitWithoutASnoozeStops() = runTest {
        val core: RingCore = core()
        core.fire(alarm("a"), snooze = null, limit = RingDeadline(1.minutes, RingDeadline.Action.Snooze))

        advanceTimeBy(2.minutes)

        assertEquals(emptyList(), core.ids())
        assertIs<LimitOutcome.Stopped>(outcomes.single())
    }

    @Test
    fun aRefusedOrThrowingSnoozeAtTheLimitKeepsRingingAndTriesAgain() = runTest {
        val core: RingCore = core()
        refuse()
        core.fire(alarm("a"), limit = RingDeadline(1.minutes, RingDeadline.Action.Snooze))
        advanceTimeBy(1.minutes + 1.seconds)
        recording.resultFor = { throw IllegalStateException("resolver") }
        advanceTimeBy(1.minutes)

        assertEquals(listOf("a"), core.ids())
        assertEquals(2, outcomes.filterIsInstance<LimitOutcome.SnoozeRefused>().size)

        recording.resultFor = { AlarmScheduleResult.AlarmClock }
        advanceTimeBy(1.minutes)

        assertEquals(emptyList(), core.ids())
        assertIs<LimitOutcome.Snoozed>(outcomes.last())
    }

    @Test
    fun theLimitOfAStoppedRingDoesNotEndTheNextOne() = runTest {
        val core: RingCore = core()
        val limit = RingDeadline(1.minutes, RingDeadline.Action.Stop)
        core.fire(alarm("a"), limit = limit)
        advanceTimeBy(40.seconds)
        core.stop("a")
        core.fire(alarm("a"), limit = limit)

        advanceTimeBy(40.seconds)

        assertEquals(listOf("a"), core.ids())
        assertTrue(outcomes.isEmpty())
    }

    @Test
    fun aSecondFiringDoesNotExtendTheLimit() = runTest {
        val core: RingCore = core()
        val limit = RingDeadline(1.minutes, RingDeadline.Action.Stop)
        core.fire(alarm("a"), limit = limit)
        advanceTimeBy(40.seconds)
        core.fire(alarm("a"), limit = limit)

        advanceTimeBy(21.seconds)

        assertEquals(emptyList(), core.ids())
        assertEquals(1, outcomes.size)
    }

    @Test
    fun aLimitMustBePositive() {
        assertFailsWith<IllegalArgumentException> { RingDeadline(Duration.ZERO, RingDeadline.Action.Stop) }
    }

    /** Holds every `schedule` at [gate] before it reaches [delegate], then runs [afterArming]. */
    private class Gated(
        private val delegate: AlarmScheduler,
        private val gate: CompletableDeferred<Unit>,
        private val afterArming: suspend () -> Unit = {},
    ) : AlarmScheduler by delegate {
        override suspend fun schedule(alarm: ScheduledAlarm): AlarmScheduleResult {
            gate.await()
            return delegate.schedule(alarm).also { afterArming() }
        }
    }
}
