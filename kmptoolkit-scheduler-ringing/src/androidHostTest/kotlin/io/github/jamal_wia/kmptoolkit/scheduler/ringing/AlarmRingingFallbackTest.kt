package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.AudioAttributes
import android.os.Build
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 26, 31, 33, 34, 35], shadows = [FullScreenShadowNotificationManager::class])
class AlarmRingingFallbackTest {

    @Before
    fun grant() {
        allow()
    }

    @After
    fun reset() {
        RingingDispatch.reset()
    }

    private enum class Missing { ForegroundService, SystemExempted, Vibrate, WakeLock, ExactAlarm, Notifications }

    private fun take(missing: Set<Missing>) {
        val app = RuntimeEnvironment.getApplication()
        allow()
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(
            Missing.Notifications !in missing,
        )
        if (Missing.ForegroundService in missing) forbid(Manifest.permission.FOREGROUND_SERVICE)
        if (Missing.SystemExempted in missing) forbid(Manifest.permission.FOREGROUND_SERVICE_SYSTEM_EXEMPTED)
        if (Missing.Vibrate in missing) forbid(Manifest.permission.VIBRATE)
        if (Missing.WakeLock in missing) forbid(Manifest.permission.WAKE_LOCK)
        ShadowAlarmManager.setCanScheduleExactAlarms(Missing.ExactAlarm !in missing)
    }

    private fun expectedProblems(missing: Set<Missing>): Set<RingingProblem> = buildSet {
        val sdk: Int = Build.VERSION.SDK_INT
        if (Missing.ForegroundService in missing && sdk >= 28) add(RingingProblem.ForegroundServicePermission)
        if (Missing.SystemExempted in missing && sdk >= 34) add(RingingProblem.ForegroundServicePermission)
        if (Missing.Vibrate in missing) add(RingingProblem.VibratePermission)
        if (Missing.WakeLock in missing) add(RingingProblem.WakeLockPermission)
        if (Missing.ExactAlarm in missing && sdk >= 31) add(RingingProblem.ExactAlarmAccess)
        if (Missing.Notifications in missing) add(RingingProblem.NotificationsOff)
    }

    @Test
    fun everyCombinationOfMissingRightsHasItsDocumentedOutcome() = runTest {
        for (bits: Int in 0 until (1 shl Missing.entries.size)) {
            val missing: Set<Missing> = Missing.entries.filter { bits and (1 shl it.ordinal) != 0 }.toSet()
            take(missing)
            val ring = RingHarness(this)
            val sdk: Int = Build.VERSION.SDK_INT
            val blocked: Boolean = (Missing.ForegroundService in missing && sdk >= 28) ||
                (sdk >= 34 && (Missing.SystemExempted in missing || Missing.ExactAlarm in missing))
            val silenced: Boolean = Missing.Notifications in missing

            ring.fire()
            val starts: List<Intent> = ring.sent()
            starts.forEach { ring.deliver(it) }
            ring.run()

            assertEquals(!blocked, starts.size == 1, "$missing")
            assertEquals(!(blocked && silenced), ring.controller.isRinging("a").first(), "$missing")
            assertEquals(blocked && !silenced, ring.posted("a")?.let { it.flags and Notification.FLAG_INSISTENT != 0 } == true, "$missing")
            val problems: Set<RingingProblem> = expectedProblems(missing)
            val degraded: List<AlarmRingingEvent.Degraded> = ring.events.filterIsInstance<AlarmRingingEvent.Degraded>()
            if (problems.isEmpty() && !blocked) {
                assertEquals(emptyList(), degraded, "$missing")
            } else {
                assertEquals(problems, degraded.single().problems, "$missing")
                assertEquals(blocked, degraded.single().onlyNotification, "$missing")
            }
            assertEquals(problems, ring.controller.readiness(), "$missing")
            ring.controller.cancel("a")
            ring.run()
            ring.sent()
            RingingDispatch.reset()
        }
    }

    @Test
    fun aRingWithNoVisibleControlStopsAfterOneMinute() = runTest {
        notificationsOff(RuntimeEnvironment.getApplication())
        val ring = RingHarness(this)
        ring.ring()
        assertEquals(1, ring.players.playing.size)

        advanceTimeBy(1.minutes - 1.seconds)
        ring.run()
        assertEquals(1, ring.players.playing.size)
        advanceTimeBy(2.seconds)
        ring.run()

        assertEquals(emptyList(), ring.players.playing)
        assertEquals(AlarmStopReason.Limit, assertIs<AlarmRingingEvent.Stopped>(ring.events.last()).by)
    }

    @Test
    fun aRefusedForegroundStartGivesTheFallbackNotification() = runTest {
        val ring = RingHarness(this)
        ring.context.refusal = IllegalStateException("ForegroundServiceStartNotAllowedException")

        ring.fire()

        val shown: Notification = assertNotNull(ring.posted("a"))
        assertTrue(shown.flags and Notification.FLAG_INSISTENT != 0)
        assertEquals(listOf("stop", "snooze"), shown.buttons())
        assertEquals(
            AlarmRingingEvent.Degraded("a", emptySet(), onlyNotification = true),
            ring.events.last(),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel: NotificationChannel = ring.notifications.getNotificationChannel(shown.channelId)
            assertEquals(FALLBACK_CHANNEL, channel.id)
            assertNotNull(channel.sound)
            assertEquals(AudioAttributes.USAGE_ALARM, channel.audioAttributes.usage)
            assertNull(ring.notifications.getNotificationChannel(CHANNEL).sound)
        }
    }

    private suspend fun TestScope.fallback(): RingHarness {
        val ring = RingHarness(this)
        ring.context.refusal = SecurityException("no")
        ring.fire()
        return ring
    }

    @Test
    fun theFallbackButtonsStopAndSnooze() = runTest {
        val stopped: RingHarness = fallback()
        stopped.press(assertNotNull(stopped.posted("a")), "stop")
        assertNull(stopped.posted("a"))
        assertEquals(emptyList(), stopped.controller.ringing.value)

        val snoozed: RingHarness = fallback()
        snoozed.press(assertNotNull(snoozed.posted("a")), "snooze")
        assertNull(snoozed.posted("a"))
        assertEquals(listOf("a#snooze"), snoozed.scheduler.armed.map { it.id })
    }

    @Test
    fun aSwipedFallbackNotificationComesBack() = runTest {
        val ring: RingHarness = fallback()
        val shown: Notification = assertNotNull(ring.posted("a"))
        ring.notifications.cancel("a", NOTIFICATION_ID)

        ring.send(shown.deleteIntent)

        assertTrue(assertNotNull(ring.posted("a")).flags and Notification.FLAG_INSISTENT != 0)
    }

    @Test
    fun theButtonsOfANotificationThatOutlivedItsProcessStillWork() = runTest {
        val dead: RingHarness = fallback()
        val shown: Notification = assertNotNull(dead.posted("a"))

        val stopped = RingHarness(this)
        stopped.press(shown, "stop")
        assertNull(stopped.posted("a"))
        assertEquals(AlarmRingingEvent.Stopped("a", AlarmStopReason.Button), stopped.events.single())

        val snoozed = RingHarness(this)
        snoozed.press(shown, "snooze")
        assertEquals(listOf("a#snooze"), snoozed.scheduler.armed.map { it.id })
        assertIs<AlarmRingingEvent.Snoozed>(snoozed.events.single())

        val swiped = RingHarness(this)
        swiped.send(shown.deleteIntent)
        assertEquals(listOf("a"), swiped.controller.ringing.value.map { it.id })
        assertNotNull(swiped.posted("a"))
    }

    @Test
    fun stopAndCancelInANewProcessRemoveTheLingeringNotification() = runTest {
        fallback()
        val ring = RingHarness(this)

        ring.controller.stop("a")
        assertNull(ring.posted("a"))

        fallback()
        ring.controller.cancel("a")
        assertNull(ring.posted("a"))
    }

    @Test
    fun aButtonWithoutAConfiguredRingingStillSilences() = runTest {
        val ring: RingHarness = fallback()
        val shown: Notification = assertNotNull(ring.posted("a"))
        RingingDispatch.reset()

        ring.send(shown.actions.first().actionIntent)

        assertNull(ring.posted("a"))
    }

    @Test
    fun aMissingFullScreenRightIsReportedUnlessTheAlarmTakesNoScreen() = runTest {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@runTest
        FullScreenShadowNotificationManager.allowed = false
        forbid(Manifest.permission.USE_FULL_SCREEN_INTENT)
        val ring = RingHarness(this)
        val screen: PendingIntent = PendingIntent.getActivity(
            ring.app,
            1,
            Intent("screen").setPackage(ring.app.packageName),
            PendingIntent.FLAG_IMMUTABLE,
        )
        ring.presented = {
            val shown: RingScreen = when (it.id) {
                "a" -> RingScreen.Custom(screen)
                "b" -> RingScreen.None
                else -> RingScreen.BuiltIn // No screen yet, so no right is missing.
            }
            presentation().copy(platform = AndroidRingOptions(screen = shown))
        }

        ring.fire(alarm("a"))
        ring.fire(alarm("b"))
        ring.fire(alarm("c"))
        ring.run()

        val degraded: List<AlarmRingingEvent.Degraded> = ring.events.filterIsInstance<AlarmRingingEvent.Degraded>()
        assertEquals(listOf("a"), degraded.map { it.id })
        assertEquals(setOf(RingingProblem.FullScreenIntent), degraded.single().problems)
        assertFalse(degraded.single().onlyNotification)
    }

    /** Call after the controller exists: it is the one that creates the channels. */
    private fun block(ring: RingHarness, channel: String) {
        ring.notifications.getNotificationChannel(channel).importance = NotificationManager.IMPORTANCE_NONE
    }

    @Test
    fun aBlockedFallbackChannelIsReportedAndEndsTheRingThatNeededIt() = runTest {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return@runTest
        val ring = RingHarness(this)
        block(ring, FALLBACK_CHANNEL)
        assertEquals(setOf(RingingProblem.NotificationsOff), ring.controller.readiness())
        ring.context.refusal = SecurityException("no")

        ring.fire()
        ring.run()

        assertNull(ring.posted("a"))
        assertEquals(emptyList(), ring.controller.ringing.value)
        assertEquals(
            listOf(
                AlarmRingingEvent.Degraded("a", setOf(RingingProblem.NotificationsOff), onlyNotification = true),
                AlarmRingingEvent.Stopped("a", AlarmStopReason.NothingToShow),
            ),
            ring.events.drop(1),
        )
    }

    @Test
    fun aBlockedRingingChannelDoesNotShortenAVisibleFallback() = runTest {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return@runTest
        // Known before the start, and found only when the system refuses it.
        for (known: Boolean in listOf(true, false)) {
            allow()
            if (known) forbid(Manifest.permission.FOREGROUND_SERVICE)
            if (known && Build.VERSION.SDK_INT < Build.VERSION_CODES.P) continue
            val ring = RingHarness(this)
            block(ring, CHANNEL)
            if (!known) ring.context.refusal = SecurityException("no")
            assertTrue(RingingProblem.NotificationsOff in ring.controller.readiness())

            ring.fire()
            advanceTimeBy(5.minutes)
            ring.run()

            assertEquals(listOf("a"), ring.controller.ringing.value.map { it.id }, "known=$known")
            val degraded = ring.events.filterIsInstance<AlarmRingingEvent.Degraded>().single()
            assertFalse(RingingProblem.NotificationsOff in degraded.problems, "known=$known")
            ring.controller.cancel("a")
            ring.run()
            RingingDispatch.reset()
        }
    }

    @Test
    fun aSwipedNotificationWithNothingLeftToShowSaysWhy() = runTest {
        val dead: RingHarness = fallback()
        val shown: Notification = assertNotNull(dead.posted("a"))
        notificationsOff(RuntimeEnvironment.getApplication())
        val ring = RingHarness(this)

        ring.send(shown.deleteIntent)

        assertEquals(emptyList(), ring.controller.ringing.value)
        assertEquals(
            listOf(
                AlarmRingingEvent.Degraded("a", setOf(RingingProblem.NotificationsOff), onlyNotification = true),
                AlarmRingingEvent.Stopped("a", AlarmStopReason.NothingToShow),
            ),
            ring.events.drop(1),
        )
    }

    @Test
    fun nothingToShowEndsWithAStopOfItsOwn() = runTest {
        notificationsOff(RuntimeEnvironment.getApplication())
        val ring = RingHarness(this)
        ring.context.refusal = SecurityException("no")

        ring.fire()

        assertEquals(AlarmRingingEvent.Stopped("a", AlarmStopReason.NothingToShow), ring.events.last())
        assertEquals(emptyList(), ring.controller.ringing.value)
    }

    @Test
    fun aStopLimitHoldsForAFallbackThroughTheSystem() = runTest {
        val dead = RingHarness(this)
        dead.presented = { presentation().copy(platform = AndroidRingOptions(limit = RingLimit(2.minutes))) }
        dead.context.refusal = SecurityException("no")
        dead.fire()
        val shown: Notification = assertNotNull(dead.posted("a"))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) assertEquals(120_000L, shown.timeoutAfter)
        dead.controller.core.stop("a") // Stands for the process the system froze or killed.
        advanceTimeBy(2.minutes)

        // The system takes it away and reports that as a dismissal, to a new process.
        val ring = RingHarness(this)
        ring.notifications.cancel("a", NOTIFICATION_ID)
        ring.send(shown.deleteIntent)

        assertNull(ring.posted("a"))
        assertEquals(listOf<AlarmRingingEvent>(AlarmRingingEvent.Stopped("a", AlarmStopReason.Limit)), ring.events)
    }
}
