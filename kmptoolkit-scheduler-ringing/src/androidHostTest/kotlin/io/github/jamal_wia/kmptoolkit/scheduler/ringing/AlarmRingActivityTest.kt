package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmFailure
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduleResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 27, 31, 33, 34, 35], shadows = [FullScreenShadowNotificationManager::class])
class AlarmRingActivityTest {

    @Before
    fun grant() {
        allow()
    }

    @After
    fun reset() {
        RingingDispatch.reset()
        ShadowPowerManager.clearWakeLocks()
    }

    private fun RingHarness.open(intent: PendingIntent): ActivityController<AlarmRingActivity> {
        val controller: ActivityController<AlarmRingActivity> =
            Robolectric.buildActivity(AlarmRingActivity::class.java, shadowOf(intent).savedIntent).setup()
        run()
        return controller
    }

    private fun ActivityController<AlarmRingActivity>.views(): List<View> {
        fun walk(view: View): List<View> = listOf(view) +
            (view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { walk(group.getChildAt(it)) } }
                .orEmpty()
        return walk(get().findViewById(android.R.id.content))
    }

    /** What is written on the screen, the clock and the buttons aside. */
    private fun ActivityController<AlarmRingActivity>.texts(): List<String> = views()
        .filter { it is TextView && it !is Button && it !is TextClock && it.visibility == View.VISIBLE }
        .map { (it as TextView).text.toString() }

    private fun ActivityController<AlarmRingActivity>.buttons(): List<Button> =
        views().filterIsInstance<Button>().filter { it.visibility == View.VISIBLE }

    /** Waits out the moment in which a changed screen ignores presses. */
    private fun TestScope.settle(ring: RingHarness) {
        advanceTimeBy(501.milliseconds)
        ring.run()
    }

    private fun ActivityController<AlarmRingActivity>.titleView(): TextView = views()
        .filterIsInstance<TextView>()
        .first { it !is Button && it !is TextClock }

    private fun ActivityController<AlarmRingActivity>.press(ring: RingHarness, label: String) {
        buttons().single { it.text.toString() == label }.performClick()
        ring.run()
    }

    private fun ActivityController<AlarmRingActivity>.closed(): Boolean = get().isFinishing

    private fun RingHarness.titles() {
        presented = { presentation().copy(title = it.id) }
    }

    private fun RingHarness.stops(): List<AlarmRingingEvent.Stopped> =
        events.filterIsInstance<AlarmRingingEvent.Stopped>()

    /** A notification left by a process that died: a new process, with nothing ringing. */
    private suspend fun TestScope.orphaned(): Pair<RingHarness, PendingIntent> {
        val dead = RingHarness(this)
        dead.context.refusal = SecurityException("no service")
        dead.fire()
        dead.run()
        val intent: PendingIntent = requireNotNull(dead.posted("a")).contentIntent
        RingingDispatch.reset()
        return RingHarness(this) to intent
    }

    @Test
    fun theDefaultAlarmTakesTheScreenWithItsTextsAndButtons() = runTest {
        val ring = RingHarness(this)
        ring.presented = { presentation().copy(body = "body", tintArgb = Color.YELLOW) }
        ring.ring()

        val screen: ActivityController<AlarmRingActivity> = ring.open(ring.front().fullScreenIntent)

        assertEquals(ring.front().contentIntent, ring.front().fullScreenIntent)
        assertEquals(listOf("title", "body"), screen.texts())
        assertEquals(listOf("snooze", "stop"), screen.buttons().map { it.text.toString() })
        assertTrue(screen.views().any { it is TextClock })
        screen.buttons().forEach {
            assertEquals(Color.YELLOW, it.backgroundTintList?.defaultColor)
            assertEquals(Color.BLACK, it.currentTextColor)
        }
        assertFalse(screen.closed())
    }

    @Test
    fun itShowsOverTheLockScreenAndTurnsTheDisplayOn() = runTest {
        val ring = RingHarness(this)
        ring.ring()

        val activity: AlarmRingActivity = ring.open(ring.front().fullScreenIntent).get()

        val flags: Int = activity.window.attributes.flags
        assertTrue(flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            assertTrue(shadowOf(activity).showWhenLocked)
            assertTrue(shadowOf(activity).turnScreenOn)
        } else {
            @Suppress("DEPRECATION")
            val wanted: Int =
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            assertEquals(wanted, flags and wanted)
        }
    }

    @Test
    fun theComponentIsPrivateAndTakesTheStyleAnAppCanRedefine() = runTest {
        val app = RingHarness(this).app

        val info: ActivityInfo =
            app.packageManager.getActivityInfo(ComponentName(app, AlarmRingActivity::class.java), 0)

        assertFalse(info.exported)
        assertEquals("KMPToolkitRingingScreen", app.resources.getResourceEntryName(info.themeResource))
    }

    @Test
    fun theStopButtonStopsAsAButtonAndCloses() = runTest {
        val ring = RingHarness(this)
        ring.ring()
        val screen: ActivityController<AlarmRingActivity> = ring.open(ring.front().fullScreenIntent)

        screen.press(ring, "stop")

        assertEquals(emptyList(), ring.controller.ringing.value)
        assertEquals(listOf(AlarmStopReason.Button), ring.stops().map { it.by })
        assertEquals(emptyList(), ring.players.playing)
        assertTrue(screen.closed())
    }

    @Test
    fun theSnoozeButtonSnoozesAndCloses() = runTest {
        val ring = RingHarness(this)
        ring.ring()
        val screen: ActivityController<AlarmRingActivity> = ring.open(ring.front().fullScreenIntent)

        screen.press(ring, "snooze")

        assertIs<AlarmRingingEvent.Snoozed>(ring.events.last())
        assertEquals(listOf("a#snooze"), ring.scheduler.armed.map { it.id })
        assertTrue(screen.closed())
    }

    @Test
    fun aRefusedSnoozeStaysAndCanBePressedAgain() = runTest {
        val ring = RingHarness(this)
        ring.ring()
        ring.scheduler.resultFor = { AlarmScheduleResult.Failed(AlarmFailure.PlatformError("cap")) }
        val screen: ActivityController<AlarmRingActivity> = ring.open(ring.front().fullScreenIntent)

        screen.press(ring, "snooze")
        screen.press(ring, "snooze")

        assertEquals(2, ring.events.filterIsInstance<AlarmRingingEvent.SnoozeRefused>().size)
        assertEquals(1, ring.players.playing.size)
        assertFalse(screen.closed())
    }

    @Test
    fun aSlowListenerDoesNotHoldBackTheNextAlarmsButton() = runTest {
        val ring = RingHarness(this)
        ring.titles()
        ring.ring(alarm("a"))
        ring.ring(alarm("b"))
        val heard = CompletableDeferred<Unit>()
        ring.listening = { if (it is AlarmRingingEvent.Stopped) heard.await() }
        val screen: ActivityController<AlarmRingActivity> =
            ring.open(requireNotNull(ring.posted("b")).fullScreenIntent)

        screen.press(ring, "stop")
        settle(ring)
        screen.press(ring, "stop")

        assertEquals(emptyList(), ring.controller.ringing.value)
        assertTrue(screen.closed())
        heard.complete(Unit)
    }

    @Test
    fun itFollowsTheNewestAlarmAndAnOlderNotificationOpensItsOwn() = runTest {
        val ring = RingHarness(this)
        ring.titles()
        ring.ring(alarm("a"))
        val screen: ActivityController<AlarmRingActivity> = ring.open(ring.front().fullScreenIntent)

        ring.ring(alarm("b"))
        assertEquals("b", screen.texts().first())

        screen.newIntent(shadowOf(ring.front().contentIntent).savedIntent)
        ring.run()
        assertEquals("a", screen.texts().first())

        settle(ring)
        screen.press(ring, "stop")
        assertEquals("b", screen.texts().first())
        assertFalse(screen.closed())

        settle(ring)
        screen.press(ring, "stop")
        assertTrue(screen.closed())
    }

    @Test
    fun anAlarmEndedElsewhereClosesTheScreen() = runTest {
        val ends: List<suspend (RingHarness) -> Unit> = listOf(
            { it.controller.stop("a") },
            { it.controller.snooze("a") },
            { it.controller.cancel("a") },
            { it.press(it.front(), "stop") },
            { advanceTimeBy(2.minutes + 1.seconds) },
        )
        for (end: suspend (RingHarness) -> Unit in ends) {
            val ring = RingHarness(this)
            ring.presented = { presentation().copy(platform = AndroidRingOptions(limit = RingLimit(2.minutes))) }
            ring.ring()
            val screen: ActivityController<AlarmRingActivity> = ring.open(ring.front().fullScreenIntent)

            end(ring)
            ring.run()

            assertTrue(screen.closed())
            screen.destroy()
            ring.destroyService()
            RingingDispatch.reset()
        }
    }

    @Test
    fun leavingTheScreenDoesNotStopTheAlarm() = runTest {
        val ring = RingHarness(this)
        ring.ring()
        val screen: ActivityController<AlarmRingActivity> = ring.open(ring.front().fullScreenIntent)

        screen.pause().stop().destroy()
        ring.run()

        assertEquals(listOf("a"), ring.controller.ringing.value.map { it.id })
        assertEquals(1, ring.players.playing.size)
    }

    @Test
    fun aRecreatedScreenShowsTheSameAlarm() = runTest {
        val ring = RingHarness(this)
        ring.titles()
        ring.ring(alarm("a"))
        ring.ring(alarm("b"))
        val screen: ActivityController<AlarmRingActivity> = ring.open(ring.front().contentIntent)
        assertEquals("a", screen.texts().first())

        screen.recreate()
        ring.run()

        assertEquals("a", screen.texts().first())
        assertFalse(screen.closed())
    }

    @Test
    fun anAlarmNoRingHoldsYetIsShownFromTheIntentUntilItsRingComesBack() = runTest {
        val (ring: RingHarness, intent: PendingIntent) = orphaned()

        val screen: ActivityController<AlarmRingActivity> = ring.open(intent)

        assertEquals(listOf("title"), screen.texts())
        assertFalse(screen.closed())

        ring.presented = { presentation().copy(title = "back") }
        ring.ring()
        assertEquals("back", screen.texts().first())
        screen.press(ring, "stop")
        assertTrue(screen.closed())
    }

    @Test
    fun theStopButtonOfAnAlarmNoRingHoldsStopsIt() = runTest {
        val (ring: RingHarness, intent: PendingIntent) = orphaned()
        val screen: ActivityController<AlarmRingActivity> = ring.open(intent)

        screen.press(ring, "stop")

        assertEquals(listOf(AlarmStopReason.Button), ring.stops().map { it.by })
        assertEquals(null, ring.posted("a"))
        assertTrue(screen.closed())
    }

    @Test
    fun theSnoozeButtonOfAnAlarmNoRingHoldsSnoozesIt() = runTest {
        val (ring: RingHarness, intent: PendingIntent) = orphaned()
        val screen: ActivityController<AlarmRingActivity> = ring.open(intent)

        screen.press(ring, "snooze")

        assertIs<AlarmRingingEvent.Snoozed>(ring.events.last())
        assertEquals(listOf("a#snooze"), ring.scheduler.armed.map { it.id })
        assertTrue(screen.closed())
    }

    @Test
    fun anAlarmNoRingHoldsAnsweredOnItsNotificationClosesTheScreen() = runTest {
        val (ring: RingHarness, intent: PendingIntent) = orphaned()
        val screen: ActivityController<AlarmRingActivity> = ring.open(intent)

        ring.press(requireNotNull(ring.posted("a")), "stop")

        assertTrue(screen.closed())
        assertEquals(1, ring.stops().size)
    }

    @Test
    fun withoutAStopTextATouchStops() = runTest {
        val ring = RingHarness(this)
        ring.presented = { error("no text") }
        ring.ring()
        val screen: ActivityController<AlarmRingActivity> = ring.open(ring.front().fullScreenIntent)
        assertEquals(emptyList(), screen.buttons())

        screen.views().single { it.isClickable && it !is Button }.performClick()
        ring.run()

        assertEquals(emptyList(), ring.controller.ringing.value)
        assertTrue(screen.closed())
    }

    @Test
    fun withoutAConfiguredRingingItSilencesTheNotificationAndCloses() = runTest {
        val ring = RingHarness(this)
        ring.context.refusal = SecurityException("no service")
        ring.fire()
        ring.run()
        val notification: Notification = requireNotNull(ring.posted("a"))
        RingingDispatch.reset()

        val screen: ActivityController<AlarmRingActivity> = ring.open(notification.contentIntent)

        assertTrue(screen.closed())
        assertEquals(null, ring.posted("a"))
    }

    /** The system takes a full-screen intent from a new notification only, so the first one needs it. */
    @Test
    fun aRestoredRingOpensItsScreenFromTheFirstNotificationWithoutAskingTheApp() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val own: PendingIntent =
            PendingIntent.getActivity(app, 1, Intent("screen").setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE)
        for (chosen: RingScreen in listOf(RingScreen.BuiltIn, RingScreen.Custom(own), RingScreen.None)) {
            val shown: RingPresentation = presentation().copy(platform = AndroidRingOptions(screen = chosen))
            val dead = RingHarness(this)
            dead.presented = { shown }
            dead.fire()
            val start: Intent = dead.sent().single()
            RingingDispatch.reset()
            val ring = RingHarness(this)
            var asked = 0
            ring.presented = {
                asked++
                shown
            }
            val service: ServiceController<AlarmRingService> =
                Robolectric.buildService(AlarmRingService::class.java).create()

            service.get().onStartCommand(start, 0, 1)

            val first: PendingIntent? = shadowOf(service.get()).lastForegroundNotification.fullScreenIntent
            assertEquals(0, asked)
            when (chosen) {
                RingScreen.BuiltIn -> assertNotNull(first)
                is RingScreen.Custom -> assertEquals(own, first)
                RingScreen.None -> assertNull(first)
            }
            ring.run()
            assertEquals(first, shadowOf(service.get()).lastForegroundNotification.fullScreenIntent)
            ring.controller.stop("a")
            ring.run()
            service.destroy()
            RingingDispatch.reset()
        }
    }

    @Test
    fun theScreenAsksTheAppOffTheMainThreadAndDrawsWhenItAnswered() = runTest {
        val (ring: RingHarness, intent: PendingIntent) = orphaned()
        var asked = 0
        ring.presented = {
            asked++
            presentation()
        }

        val screen: ActivityController<AlarmRingActivity> =
            Robolectric.buildActivity(AlarmRingActivity::class.java, shadowOf(intent).savedIntent).setup()
        assertEquals(0, asked)
        assertTrue(screen.buttons().none { it.isShown })
        ring.run()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, asked)
        assertTrue(screen.buttons().all { it.isShown })
        assertEquals(listOf("snooze", "stop"), screen.buttons().map { it.text.toString() })
    }

    @Test
    fun aRefusedSnoozeStillBeingReportedDoesNotHoldBackStop() = runTest {
        val ring = RingHarness(this)
        ring.ring()
        ring.scheduler.resultFor = { AlarmScheduleResult.Failed(AlarmFailure.PlatformError("cap")) }
        val heard = CompletableDeferred<Unit>()
        ring.listening = { if (it is AlarmRingingEvent.SnoozeRefused) heard.await() }
        val screen: ActivityController<AlarmRingActivity> = ring.open(ring.front().fullScreenIntent)

        screen.press(ring, "snooze")
        screen.press(ring, "stop")

        assertEquals(emptyList(), ring.controller.ringing.value)
        assertTrue(screen.closed())
        heard.complete(Unit)
    }

    @Test
    fun aRecreationKeepsTheNewerAlarmItHadTurnedTo() = runTest {
        val ring = RingHarness(this)
        ring.titles()
        ring.ring(alarm("a"))
        val screen: ActivityController<AlarmRingActivity> = ring.open(ring.front().fullScreenIntent)
        ring.ring(alarm("b"))
        assertEquals("b", screen.texts().first())

        screen.recreate()
        ring.run()

        assertEquals("b", screen.texts().first())
    }

    @Test
    fun aSecondTapOfADoubleTapDoesNotStopTheNextAlarm() = runTest {
        val ring = RingHarness(this)
        ring.titles()
        ring.ring(alarm("a"))
        ring.ring(alarm("b"))
        val screen: ActivityController<AlarmRingActivity> = ring.open(ring.front().contentIntent)
        settle(ring)
        val first: String = screen.texts().first()

        screen.press(ring, "stop")
        screen.press(ring, "stop")

        assertEquals(1, ring.controller.ringing.value.size)
        assertTrue(ring.controller.ringing.value.none { it.id == first })
        settle(ring)
        screen.press(ring, "stop")
        assertEquals(emptyList(), ring.controller.ringing.value)
    }

    @Test
    fun aChangeOfAlarmUpdatesTheSameViewsAndTheTitleIsAnnounced() = runTest {
        val ring = RingHarness(this)
        ring.titles()
        ring.ring(alarm("a"))
        val screen: ActivityController<AlarmRingActivity> = ring.open(ring.front().fullScreenIntent)
        val title: TextView = screen.titleView()
        val stop: Button = screen.buttons().single { it.text.toString() == "stop" }

        ring.ring(alarm("b"))

        assertSame(title, screen.titleView())
        assertSame(stop, screen.buttons().single { it.text.toString() == "stop" })
        assertEquals("b", title.text.toString())
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE, title.accessibilityLiveRegion)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) assertTrue(title.isAccessibilityHeading)
    }

    @Test
    fun theButtonsAreOnScreenInALowWindowWithALargeFontAndALongText() = runTest {
        for (window: String in listOf("w640dp-h320dp-land", "w320dp-h640dp-port")) {
            RuntimeEnvironment.setQualifiers(window)
            RuntimeEnvironment.setFontScale(2f)
            val ring = RingHarness(this)
            ring.presented = { presentation().copy(body = "a long text ".repeat(40)) }
            ring.ring()
            val screen: ActivityController<AlarmRingActivity> = ring.open(ring.front().fullScreenIntent)
            shadowOf(Looper.getMainLooper()).idle()
            val content: View = screen.get().findViewById(android.R.id.content)

            assertEquals(2, screen.buttons().size)
            for (button: Button in screen.buttons()) {
                var bottom: Int = button.bottom
                var parent: View = button.parent as View
                while (parent !== content) {
                    assertFalse(parent is ScrollView)
                    bottom += parent.top
                    parent = parent.parent as View
                }
                assertTrue(button.height > 0 && button.width > 0)
                assertTrue(bottom <= content.height, "$window: $bottom > ${content.height}")
            }
            ring.controller.stop("a")
            ring.run()
            screen.destroy()
            ring.destroyService()
            RingingDispatch.reset()
        }
    }

    @Test
    fun eachLaterAlarmPostsANewNotificationThatTakesTheScreen() = runTest {
        val ring = RingHarness(this)
        ring.titles()
        ring.ring(alarm("a"))
        assertNull(ring.posted("b"))

        ring.ring(alarm("b"))

        assertEquals("a", ring.front().title())
        assertNotNull(requireNotNull(ring.posted("b")).fullScreenIntent)

        ring.controller.stop("a")
        ring.run()

        assertEquals("b", ring.front().title())
        assertNull(ring.posted("b"))
    }

    /** The screen intent of the alarm `a`, if one was made: its data is the id in hex. */
    private fun RingHarness.madeScreenIntent(): PendingIntent? = PendingIntent.getActivity(
        app,
        "a".hashCode(),
        Intent(app, AlarmRingActivity::class.java).setData(Uri.parse("kmptoolkit-ringing://alarm/0061")),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
    )

    @Test
    @Config(shadows = [FullScreenShadowNotificationManager::class, RecordingShadowService::class])
    fun aLateStartOfAnEndedAlarmOpensNoScreen() = runTest {
        RecordingShadowService.foregrounded.clear()
        val ring = RingHarness(this)
        ring.fire()
        val start: Intent = ring.sent().single()
        ring.controller.stop("a")
        val service: ServiceController<AlarmRingService> =
            Robolectric.buildService(AlarmRingService::class.java).create()

        service.get().onStartCommand(start, 0, 1)
        ring.run()

        // Robolectric reports one start twice from API 34, where one override calls the other.
        assertTrue(RecordingShadowService.foregrounded.isNotEmpty())
        assertTrue(RecordingShadowService.foregrounded.all { it.fullScreenIntent == null })
    }

    @Test
    fun aRingingAlarmHasAScreenIntentOfItsOwn() = runTest {
        val ring = RingHarness(this)

        ring.ring()

        assertEquals(ring.front().fullScreenIntent, ring.madeScreenIntent())
    }
}
