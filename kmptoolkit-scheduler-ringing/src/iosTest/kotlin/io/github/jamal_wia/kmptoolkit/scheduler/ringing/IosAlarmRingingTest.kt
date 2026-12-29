package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmClockUnavailable
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmDelivery
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmNotification
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private const val NOW: Long = 1_000_000

class IosAlarmRingingTest {

    private val kit: FakeAlarmKit = FakeAlarmKit()
    private var presentation: RingPresentation = RingPresentation(title = "Wake", stopLabel = "Stop")
    private var resolved: Int = 0
    private var clock: Long = NOW
    private val scheduler: FakeScheduler = FakeScheduler()
    private val ringing: AlarmKitRinging = AlarmKitRinging(
        scheduler = { scheduler },
        presentations = {
            resolved++
            presentation
        },
        port = kit,
        now = { clock },
        replacingNotification = kit::replacingNotification,
    )

    private val snoozing: RingPresentation =
        RingPresentation(title = "Wake", stopLabel = "Stop", snooze = RingSnooze("Later", 9.minutes))

    private fun alarm(id: String = "a", fireAt: Long = NOW + 60_000): ScheduledAlarm = ScheduledAlarm(
        id = id,
        type = "wake",
        fireAtEpochMillis = fireAt,
        notification = AlarmNotification("t", "b", "c"),
        payload = mapOf("k" to "v"),
        delivery = AlarmDelivery.AlarmClock(),
    )

    private suspend fun arm(id: String = "a", fireAt: Long = NOW + 60_000): AlarmClockUnavailable? =
        ringing.engine.schedule(alarm(id, fireAt))

    private fun slot(index: Int, id: String = "a"): String = alarmKitIdentifier(id, index)

    @Test
    fun identifiersAreDerivedFromTheIdAndTheSlot() {
        assertEquals("135C2012-2FC3-88E1-9688-947E1DD6B0FB", alarmKitIdentifier("a"))
        assertEquals("BBAE2222-1ACD-83F0-ABD5-CD7C8CBB1E6F", alarmKitIdentifier("a", 1))
        assertEquals("0C1C95CC-F34B-8021-BD4E-C65207986119", alarmKitIdentifier("wake-up"))
        assertEquals("4171E72F-AA97-82DC-B4F2-64F8189D1BEF", alarmKitIdentifier("будильник", 3))
        assertFailsWith<IllegalArgumentException> { alarmKitIdentifier("a", ALARM_KIT_SLOTS) }
        assertFailsWith<IllegalArgumentException> { alarmKitIdentifier("a", -1) }
    }

    @Test
    fun theEngineArmsAFixedAlarmFromThePresentation() = runTest {
        presentation = snoozing.copy(tintArgb = 0x11223344, soundFileName = "s.caf")

        assertNull(arm())

        val request: AlarmKitRequest = kit.requests.getValue(slot(0))
        assertEquals(AlarmKitSchedule.Fixed(NOW + 60_000), request.schedule)
        assertEquals("Wake", request.title)
        assertEquals("Stop", request.stopLabel)
        assertEquals(SecondaryButton("Later", "zzz", null), request.secondary)
        assertEquals(540.0, request.postAlertSeconds)
        assertNull(request.preAlertSeconds)
        assertEquals("Wake", request.countdownTitle)
        assertEquals(0x11223344, request.tintArgb)
        assertEquals("s.caf", request.soundFileName)
        assertEquals(mapOf("k" to "v", "kmptoolkit_alarm_id" to "a"), request.metadata)
    }

    @Test
    fun aPastInstantIsMovedJustAhead() = runTest {
        arm(fireAt = NOW - 5_000)

        assertEquals(AlarmKitSchedule.Fixed(NOW + 1_000), kit.requests.getValue(slot(0)).schedule)
    }

    @Test
    fun aStopOnlyAlarmHasNoCountdownAndNeedsNoWidget() = runTest {
        kit.hasWidgetExtension = false

        assertNull(arm())

        val request: AlarmKitRequest = kit.requests.getValue(slot(0))
        assertNull(request.secondary)
        assertNull(request.countdownTitle)
        assertNull(request.postAlertSeconds)
    }

    @Test
    fun aSnoozeOrACountdownWithoutAWidgetExtensionIsRefused() = runTest {
        kit.hasWidgetExtension = false

        presentation = snoozing
        assertEquals(AlarmClockUnavailable.NotConfigured, arm())

        val counting = RingPresentation(
            title = "T",
            stopLabel = "S",
            platform = AlarmKitOptions(countdown = AlarmKitCountdown(title = "c", preAlert = 1.minutes)),
        )
        assertEquals(AlarmClockUnavailable.NotConfigured, ringing.schedule(AlarmKitAlarm("a", null, counting)))
        assertTrue(kit.calls.isEmpty())
    }

    @Test
    fun aCustomButtonTakesThePlaceOfTheSnoozeButtonAndKeepsItsDuration() = runTest {
        presentation = snoozing.copy(
            platform = AlarmKitOptions(
                customButton = AlarmKitCustomButton("Open", "arrow.up", FakeIntent),
                stopIntent = FakeIntent,
            ),
        )

        assertNull(arm())

        val request: AlarmKitRequest = kit.requests.getValue(slot(0))
        assertEquals(SecondaryButton("Open", "arrow.up", FakeIntent), request.secondary)
        assertEquals(540.0, request.postAlertSeconds)
        assertEquals(FakeIntent, request.stopIntent)
        kit.set(slot(0), AlarmKitState.Alerting)
        assertTrue(ringing.snooze("a"))
    }

    @Test
    fun theSchedulerAlarmAlertsAtItsFireTimeWithoutAPreAlert() = runTest {
        kit.hasWidgetExtension = false
        presentation = RingPresentation(
            title = "T",
            stopLabel = "S",
            platform = AlarmKitOptions(countdown = AlarmKitCountdown(title = "c", preAlert = 1.minutes)),
        )

        assertNull(arm())

        val request: AlarmKitRequest = kit.requests.getValue(slot(0))
        assertNull(request.preAlertSeconds)
        assertEquals(AlarmKitSchedule.Fixed(NOW + 60_000), request.schedule)
    }

    @Test
    fun aLightTintGetsDarkButtonText() = runTest {
        for ((tint, dark) in listOf(null to false, 0xFF000080.toInt() to false, 0xFFFFEB3B.toInt() to true)) {
            presentation = snoozing.copy(tintArgb = tint)
            arm()
            assertEquals(dark, kit.requests.getValue(kit.held.keys.single()).darkButtonText, "tint $tint")
        }
    }

    @Test
    fun scheduleReplacesThePendingNotificationOnlyWhenItArmed() = runTest {
        kit.notifications += "a"
        kit.limit = 0
        val weekly: AlarmKitAlarm = weekly()

        assertEquals(AlarmClockUnavailable.LimitReached, ringing.schedule(weekly))
        assertEquals(setOf("a"), kit.notifications)

        kit.limit = 1
        assertNull(ringing.schedule(weekly))
        assertTrue(kit.notifications.isEmpty())
    }

    @Test
    fun aFixedAlarmWithAPreAlertIsReplacedBeforeItsFirstAlertAndKeptWhenSnoozed() = runTest {
        val counting = AlarmKitAlarm(
            id = "a",
            schedule = AlarmKitSchedule.Fixed(NOW + 60_000),
            presentation = snoozing.copy(
                platform = AlarmKitOptions(countdown = AlarmKitCountdown(title = "c", preAlert = 1.minutes)),
            ),
        )
        ringing.schedule(counting)
        kit.set(slot(0), AlarmKitState.Countdown)
        clock = NOW + 90_000

        ringing.schedule(counting.copy(schedule = AlarmKitSchedule.Fixed(NOW + 600_000)))
        assertContentEquals(listOf(slot(1)), kit.held.keys.toList())

        kit.set(slot(1), AlarmKitState.Countdown)
        clock = NOW + 600_000 + 60_000
        ringing.schedule(counting.copy(schedule = AlarmKitSchedule.Fixed(NOW + 900_000)))
        ringing.engine.cancel(listOf("a"))
        assertContentEquals(listOf(slot(1)), kit.held.keys.toList())
    }

    @Test
    fun theLeadIsCountedAfterTheWaitForAnotherCall() = runTest {
        val gate: CompletableDeferred<Unit> = CompletableDeferred()
        kit.gate = gate
        val first = launch(start = CoroutineStart.UNDISPATCHED) { arm("a") }
        val second = launch(start = CoroutineStart.UNDISPATCHED) { arm("b", fireAt = NOW + 2_000) }
        clock = NOW + 10_000
        gate.complete(Unit)
        first.join()
        second.join()

        assertEquals(AlarmKitSchedule.Fixed(NOW + 11_000), kit.requests.getValue(slot(0, "b")).schedule)
    }

    @Test
    fun cancelRemovesEverySlotWhenTheAlarmsCannotBeListed() = runTest {
        presentation = snoozing
        arm()
        kit.set(slot(0), AlarmKitState.Countdown)
        arm()
        kit.set(slot(1), AlarmKitState.Alerting)
        kit.listable = false

        ringing.cancel("a")

        assertTrue(kit.held.isEmpty())
    }

    @Test
    fun nothingActsOrEmitsBlindWhenTheAlarmsCannotBeListed() = runTest {
        presentation = snoozing
        arm()
        kit.set(slot(0), AlarmKitState.Alerting)
        kit.calls.clear()
        val rings: MutableList<Boolean> = mutableListOf()
        val states: MutableList<List<AlarmKitAlarmState>> = mutableListOf()
        kit.listable = false
        val jobs = listOf(collectInto(ringing.isRinging("a"), rings), collectInto(ringing.alarms, states))

        ringing.stop("a")
        assertFalse(ringing.snooze("a"))
        ringing.pause("a")
        ringing.resume("a")

        assertTrue(kit.calls.isEmpty())
        assertTrue(rings.isEmpty())
        assertTrue(states.isEmpty())
        jobs.forEach { it.cancelAndJoin() }
    }

    @Test
    fun anIntentThatIsNotALiveActivityIntentThrowsBeforeArming() = runTest {
        presentation = snoozing.copy(platform = AlarmKitOptions(stopIntent = "text"))

        assertFailsWith<IllegalArgumentException> { arm() }

        assertTrue(kit.calls.isEmpty())
    }

    @Test
    fun everyRefusalIsTypedAndNothingPrompts() = runTest {
        val cases: List<Pair<() -> Unit, AlarmClockUnavailable>> = listOf(
            { kit.state = AlarmKitAuthorization.NotDetermined } to AlarmClockUnavailable.PermissionNotRequested,
            { kit.state = AlarmKitAuthorization.Denied } to AlarmClockUnavailable.PermissionDenied,
            { kit.hasUsageDescription = false } to AlarmClockUnavailable.NotConfigured,
            { kit.isSupported = false } to AlarmClockUnavailable.UnsupportedOsVersion,
        )
        for ((arrange, expected) in cases) {
            arrange()
            assertEquals(expected, arm())
            assertEquals(expected, ringing.schedule(AlarmKitAlarm("a", AlarmKitSchedule.Fixed(NOW), presentation)))
        }
        assertEquals(0, kit.prompts)
        assertEquals(0, resolved)
        assertTrue(kit.calls.isEmpty())
    }

    @Test
    fun aReplacementArmsTheFreeSlotAndThenRemovesThePendingOne() = runTest {
        arm()
        arm(fireAt = NOW + 120_000)

        assertContentEquals(listOf(slot(1)), kit.held.keys.toList())
        assertContentEquals(listOf("schedule ${slot(0)}", "schedule ${slot(1)}", "cancel ${slot(0)}"), kit.calls)

        arm()
        assertContentEquals(listOf(slot(0)), kit.held.keys.toList())
    }

    @Test
    fun aRefusedReplacementKeepsTheOldAlarm() = runTest {
        arm()
        kit.limit = 1

        assertEquals(AlarmClockUnavailable.LimitReached, arm(fireAt = NOW + 120_000))

        assertContentEquals(listOf(slot(0)), kit.held.keys.toList())
        assertEquals(AlarmKitSchedule.Fixed(NOW + 60_000), kit.requests.getValue(slot(0)).schedule)
    }

    @Test
    fun aSnoozedAlarmKeepsItsSlotAndTheAlarmCanStillBeReplaced() = runTest {
        presentation = snoozing
        arm()
        kit.set(slot(0), AlarmKitState.Alerting)
        assertTrue(ringing.snooze("a"))

        assertNull(arm(fireAt = NOW + 120_000))
        assertNull(arm(fireAt = NOW + 180_000))

        assertEquals(AlarmKitState.Countdown, kit.held.getValue(slot(0)).state)
        val pending: List<PortAlarm> = kit.held.values.filter { it.state == AlarmKitState.Scheduled }
        assertEquals(1, pending.size)
        assertEquals(AlarmKitSchedule.Fixed(NOW + 180_000), kit.requests.getValue(pending.single().uuid).schedule)
        assertEquals(2, kit.held.size)
    }

    @Test
    fun aReplacementFitsBesideASnoozedAndARingingAlarm() = runTest {
        presentation = snoozing
        arm()
        kit.set(slot(0), AlarmKitState.Countdown)
        arm()
        kit.set(slot(1), AlarmKitState.Alerting)

        assertNull(arm())
        assertNull(arm())

        assertEquals(3, kit.held.size)
    }

    @Test
    fun withEverySlotFiredTheReplacementIsRefusedAndNothingChanges() = runTest {
        repeat(ALARM_KIT_SLOTS) { index ->
            arm()
            kit.set(slot(index), AlarmKitState.Alerting)
        }
        val before: List<PortAlarm> = kit.held.values.toList()

        assertTrue(arm() is AlarmClockUnavailable.PlatformError)

        assertContentEquals(before, kit.held.values.toList())
    }

    @Test
    fun anOldAlarmThatStartsToAlertWhileTheNewOneIsArmedIsLeftRinging() = runTest {
        arm()
        val gate: CompletableDeferred<Unit> = CompletableDeferred()
        kit.gate = gate
        val replacing = launch(start = CoroutineStart.UNDISPATCHED) { arm(fireAt = NOW + 120_000) }
        kit.set(slot(0), AlarmKitState.Alerting)
        gate.complete(Unit)
        replacing.join()

        assertEquals(AlarmKitState.Alerting, kit.held.getValue(slot(0)).state)
        assertEquals(2, kit.held.size)
    }

    @Test
    fun aCancellationWhileArmingLeavesTheNewAlarmUnarmedAndTheOldOne() = runTest {
        arm()
        val gate: CompletableDeferred<Unit> = CompletableDeferred()
        kit.gate = gate
        val replacing = launch(start = CoroutineStart.UNDISPATCHED) { arm(fireAt = NOW + 120_000) }
        replacing.cancel()
        gate.complete(Unit)
        replacing.join()

        assertTrue(replacing.isCancelled)
        assertContentEquals(listOf(slot(0)), kit.held.keys.toList())
    }

    @Test
    fun alarmsThatCannotBeListedRefuseTheScheduleWithoutArming() = runTest {
        kit.listable = false

        assertTrue(arm() is AlarmClockUnavailable.PlatformError)
        ringing.engine.cancel(listOf("a"))

        assertTrue(kit.calls.isEmpty())
    }

    @Test
    fun theEngineCancelsOnlyWhatHasNotFired() = runTest {
        presentation = snoozing
        arm("a")
        arm("b")
        arm("c")
        kit.set(slot(0, "b"), AlarmKitState.Countdown)
        kit.set(slot(0, "c"), AlarmKitState.Alerting)

        ringing.engine.cancel(listOf("a", "b", "c", "unknown"))

        assertContentEquals(listOf(slot(0, "b"), slot(0, "c")), kit.held.keys.toList())
    }

    @Test
    fun theEngineRemovesAWeeklyAlarmAlsoWhileItAlerts() = runTest {
        ringing.schedule(weekly())
        kit.set(slot(0), AlarmKitState.Alerting)

        ringing.engine.cancel(listOf("a"))

        assertTrue(kit.held.isEmpty())
    }

    @Test
    fun aTimerThatCountsDownIsReplaced() = runTest {
        val timer = AlarmKitAlarm(
            id = "a",
            schedule = null,
            presentation = RingPresentation(
                title = "T",
                stopLabel = "S",
                platform = AlarmKitOptions(countdown = AlarmKitCountdown(title = "c", preAlert = 1.minutes)),
            ),
        )
        ringing.schedule(timer)
        kit.set(slot(0), AlarmKitState.Countdown)

        ringing.schedule(timer)

        assertContentEquals(listOf(slot(1)), kit.held.keys.toList())
        assertEquals(60.0, kit.requests.getValue(slot(1)).preAlertSeconds)
    }

    @Test
    fun aTimerNeedsAPreAlert() {
        assertFailsWith<IllegalArgumentException> { AlarmKitAlarm("a", null, presentation) }
        assertFailsWith<IllegalArgumentException> { AlarmKitAlarm(" ", AlarmKitSchedule.Fixed(0), presentation) }
        assertFailsWith<IllegalArgumentException> { AlarmKitSchedule.Daytime(24, 0) }
        assertFailsWith<IllegalArgumentException> { AlarmKitSchedule.Daytime(0, 60) }
        assertFailsWith<IllegalArgumentException> { AlarmKitCountdown("c", preAlert = 0.minutes) }
    }

    @Test
    fun stopEndsOnlyTheRingingOne() = runTest {
        presentation = snoozing
        arm()
        kit.set(slot(0), AlarmKitState.Countdown)
        arm()

        ringing.stop("a")
        assertEquals(2, kit.held.size)

        kit.set(slot(1), AlarmKitState.Alerting)
        ringing.stop("a")
        assertContentEquals(listOf(slot(0)), kit.held.keys.toList())
    }

    @Test
    fun snoozeIsFalseUnlessARingingAlarmOffersIt() = runTest {
        arm()
        assertFalse(ringing.snooze("a"))
        kit.set(slot(0), AlarmKitState.Alerting)
        assertFalse(ringing.snooze("a"))
        assertFalse(ringing.snooze("unknown"))
        assertEquals(AlarmKitState.Alerting, kit.held.getValue(slot(0)).state)
    }

    @Test
    fun cancelRemovesTheAlarmInEveryStateThroughTheSchedulerToo() = runTest {
        presentation = snoozing
        arm()
        kit.set(slot(0), AlarmKitState.Countdown)
        arm()
        kit.set(slot(1), AlarmKitState.Alerting)
        arm()

        ringing.cancel("a")

        assertTrue(kit.held.isEmpty())
        assertContentEquals(listOf("a"), scheduler.cancelled)
    }

    @Test
    fun aThrowingSchedulerDoesNotKeepTheAlarmRinging() = runTest {
        val failing = AlarmKitRinging(
            scheduler = { FakeScheduler(onCancel = { error("boom") }) },
            presentations = { presentation },
            port = kit,
            now = { NOW },
            replacingNotification = kit::replacingNotification,
        )
        arm()
        kit.set(slot(0), AlarmKitState.Alerting)

        assertFailsWith<IllegalStateException> { failing.cancel("a") }

        assertTrue(kit.held.isEmpty())
    }

    @Test
    fun cancelRunsWithoutDeadlockThroughASchedulerThatHasTheEngine() = runTest {
        lateinit var wired: AlarmKitRinging
        wired = AlarmKitRinging(
            scheduler = { FakeScheduler(onCancel = { wired.engine.cancel(listOf(it)) }) },
            presentations = { presentation },
            port = kit,
            now = { NOW },
            replacingNotification = kit::replacingNotification,
        )
        arm()

        wired.cancel("a")

        assertTrue(kit.held.isEmpty())
    }

    @Test
    fun pauseAndResumeActOnTheCountdown() = runTest {
        presentation = snoozing
        arm()
        ringing.pause("a")
        assertEquals(AlarmKitState.Scheduled, kit.held.getValue(slot(0)).state)

        kit.set(slot(0), AlarmKitState.Countdown)
        ringing.pause("a")
        assertEquals(AlarmKitState.Paused, kit.held.getValue(slot(0)).state)

        ringing.resume("a")
        assertEquals(AlarmKitState.Countdown, kit.held.getValue(slot(0)).state)
    }

    @Test
    fun readinessNamesWhatIsMissing() = runTest {
        assertEquals(emptySet(), ringing.readiness())

        kit.hasUsageDescription = false
        kit.hasWidgetExtension = false
        for (state in listOf(AlarmKitAuthorization.NotDetermined, AlarmKitAuthorization.Denied)) {
            kit.state = state
            assertEquals(
                setOf(
                    RingingProblem.UsageDescription,
                    RingingProblem.AlarmAuthorization,
                    RingingProblem.WidgetExtension,
                ),
                ringing.readiness(),
            )
        }

        kit.isSupported = false
        assertEquals(setOf(RingingProblem.UnsupportedOsVersion), ringing.readiness())
        assertEquals(0, kit.prompts)
    }

    @Test
    fun onlyRequestAuthorizationPromptsAndOnlyWhileNotAsked() = runTest {
        kit.state = AlarmKitAuthorization.NotDetermined
        kit.hasUsageDescription = false
        assertEquals(AlarmKitAuthorization.NotDetermined, ringing.requestAuthorization())
        assertEquals(0, kit.prompts)

        kit.hasUsageDescription = true
        kit.answer = AlarmKitAuthorization.Denied
        assertEquals(AlarmKitAuthorization.Denied, ringing.requestAuthorization())
        assertEquals(AlarmKitAuthorization.Denied, ringing.requestAuthorization())
        assertEquals(1, kit.prompts)

        kit.isSupported = false
        assertEquals(AlarmKitAuthorization.Unsupported, ringing.requestAuthorization())
        assertEquals(1, kit.prompts)
    }

    @Test
    fun theFlowsFollowTheSystemAndReleaseTheObserverWhenCancelled() = runTest {
        kit.state = AlarmKitAuthorization.NotDetermined
        val authorizations: MutableList<AlarmKitAuthorization> = mutableListOf()
        val rings: MutableList<Boolean> = mutableListOf()
        val states: MutableList<List<AlarmKitAlarmState>> = mutableListOf()
        val jobs = listOf(
            collectInto(ringing.authorization, authorizations),
            collectInto(ringing.isRinging("a"), rings),
            collectInto(ringing.alarms, states),
        )
        assertEquals(3, kit.observers)

        kit.state = AlarmKitAuthorization.Authorized
        runCurrent()
        arm()
        runCurrent()
        kit.set(slot(0), AlarmKitState.Alerting)
        runCurrent()
        ringing.stop("a")
        runCurrent()

        assertContentEquals(
            listOf(AlarmKitAuthorization.NotDetermined, AlarmKitAuthorization.Authorized),
            authorizations,
        )
        assertContentEquals(listOf(false, true, false), rings)
        assertContentEquals(
            listOf(
                emptyList(),
                listOf(AlarmKitAlarmState(slot(0), AlarmKitState.Scheduled)),
                listOf(AlarmKitAlarmState(slot(0), AlarmKitState.Alerting)),
                emptyList(),
            ),
            states,
        )
        jobs.forEach { it.cancelAndJoin() }
        assertEquals(0, kit.observers)
    }

    @Test
    fun beforeIos26NothingIsAskedOfAlarmKit() = runTest {
        kit.isSupported = false

        ringing.stop("a")
        ringing.pause("a")
        ringing.resume("a")
        assertFalse(ringing.snooze("a"))
        ringing.engine.cancel(listOf("a"))
        ringing.cancel("a")

        assertFalse(ringing.isRinging("a").first())
        assertEquals(emptyList(), ringing.alarms.first())
        assertEquals(AlarmKitAuthorization.Unsupported, ringing.authorization.first())
        assertTrue(kit.calls.isEmpty())
        assertEquals(listOf("a"), scheduler.cancelled)
    }

    private fun weekly(): AlarmKitAlarm = AlarmKitAlarm(
        id = "a",
        schedule = AlarmKitSchedule.Daytime(7, 30, setOf(AlarmKitWeekday.Monday)),
        presentation = presentation,
    )

    private fun <T> TestScope.collectInto(flow: Flow<T>, into: MutableList<T>) =
        launch { flow.toList(into) }.also { runCurrent() }
}
