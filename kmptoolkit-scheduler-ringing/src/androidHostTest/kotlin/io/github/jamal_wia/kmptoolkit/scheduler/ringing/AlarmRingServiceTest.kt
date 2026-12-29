package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Vibrator
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmFailure
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduleResult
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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 26, 31, 33, 34, 35], shadows = [FullScreenShadowNotificationManager::class])
class AlarmRingServiceTest {

    @Before
    fun grant() {
        allow()
    }

    @After
    fun reset() {
        RingingDispatch.reset()
        ShadowPowerManager.clearWakeLocks()
    }

    private fun options(options: AndroidRingOptions, snooze: Boolean = true): RingPresentation =
        presentation(if (snooze) 5.minutes else null).copy(platform = options)

    private val vibrator: Vibrator
        get() {
            @Suppress("DEPRECATION")
            return RuntimeEnvironment.getApplication().getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

    private fun Notification.onChannel(channel: String): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || channelId == channel

    @Test
    fun aFiredAlarmRingsInAForegroundServiceWithSoundVibrationAndButtons() = runTest {
        val ring = RingHarness(this)

        val service: AlarmRingService = ring.ring()

        val shown: Notification = ring.front()
        assertEquals("title", shown.title())
        assertEquals(listOf("stop", "snooze"), shown.buttons())
        assertTrue(shown.onChannel(CHANNEL))
        assertEquals(0, shown.flags and Notification.FLAG_INSISTENT)
        assertEquals(1, ring.players.playing.size)
        assertEquals(1f, ring.players.playing.single().level)
        assertTrue(shadowOf(vibrator).isVibrating)
        assertTrue(assertNotNull(ShadowPowerManager.getLatestWakeLock()).isHeld)
        assertEquals("a", ring.controller.ringing.value.single().id)
        assertIs<AlarmRingingEvent.Started>(ring.events.single())
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun theStartIsRedeliveredAndTheTypeIsSystemExemptedFrom34Only() = runTest {
        val ring = RingHarness(this)
        ring.fire()
        val intent: Intent = ring.sent().single()
        val service: AlarmRingService = ring.deliver(intent)

        assertEquals(Service.START_REDELIVER_INTENT, service.onStartCommand(intent, 0, 2))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val expected: Int =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
                } else {
                    0
                }
            assertEquals(expected, service.foregroundServiceType)
        }
    }

    @Test
    fun everyExitReleasesSoundVibrationWakeLockAndFocus() = runTest {
        val exits: List<suspend (RingHarness) -> Unit> = listOf(
            { it.controller.stop("a") },
            { it.controller.snooze("a") },
            { it.controller.cancel("a") },
            { it.press(it.front(), "stop") },
            { it.press(it.front(), "snooze") },
            { it.destroyService() },
        )
        for (exit: suspend (RingHarness) -> Unit in exits) {
            val ring = RingHarness(this)
            val service: AlarmRingService = ring.ring()

            exit(ring)
            ring.run()

            assertEquals(emptyList(), ring.players.playing)
            assertFalse(shadowOf(vibrator).isVibrating)
            assertFalse(assertNotNull(ShadowPowerManager.getLatestWakeLock()).isHeld)
            val audio = ring.app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                assertNotNull(shadowOf(audio).lastAbandonedAudioFocusRequest)
            } else {
                assertNotNull(shadowOf(audio).lastAbandonedAudioFocusListener)
            }
            assertNotNull(service)
            ring.sent()
        }
    }

    @Test
    fun whenNothingRingsTheServiceLeavesTheForegroundAndStops() = runTest {
        val ring = RingHarness(this)
        val service: AlarmRingService = ring.ring()

        ring.controller.stop("a")
        ring.run()

        assertTrue(shadowOf(service).isForegroundStopped)
        assertEquals(1, shadowOf(service).stopSelfId)
        assertNull(ring.posted("a"))
        assertEquals(AlarmStopReason.Request, assertIs<AlarmRingingEvent.Stopped>(ring.events.last()).by)
    }

    @Test
    fun theSameAlarmTwiceIsOneRing() = runTest {
        val ring = RingHarness(this)
        ring.ring()

        ring.ring()

        assertEquals(1, ring.controller.ringing.value.size)
        assertEquals(1, ring.players.opened.size)
        assertEquals(1, ring.events.filterIsInstance<AlarmRingingEvent.Started>().size)
        assertNull(ring.posted("a"))
    }

    @Test
    fun theNewestAlarmSoundsAndEachHasItsOwnNotification() = runTest {
        val ring = RingHarness(this)
        ring.presented = { presentation().copy(title = it.id) }
        ring.ring(alarm("a"))
        ring.ring(alarm("b"))

        assertEquals("b", ring.front().title())
        assertEquals("a", ring.posted("a")?.title())
        assertEquals(1, ring.players.playing.size)
        assertEquals(2, ring.players.opened.size)

        ring.press(ring.front(), "stop")

        assertEquals("a", ring.front().title())
        assertNull(ring.posted("a"))
        assertNull(ring.posted("b"))
        assertEquals(1, ring.players.playing.size)
    }

    @Test
    fun aSilentAlarmMutesNothing() = runTest {
        val ring = RingHarness(this)
        ring.presented = {
            if (it.id == "a") {
                presentation()
            } else {
                options(AndroidRingOptions(sound = RingSound.Silent, vibration = RingVibration.None))
            }
        }
        ring.ring(alarm("a"))

        ring.ring(alarm("b"))

        assertEquals(1, ring.players.opened.size)
        assertEquals(1, ring.players.playing.size)
        assertTrue(shadowOf(vibrator).isVibrating)
    }

    @Test
    fun anEndedAlarmIsNotBroughtBackByTheOlderStartIntents() = runTest {
        val ring = RingHarness(this)
        ring.ring(alarm("a"))
        val service: AlarmRingService = ring.ring(alarm("b"))
        ring.sent()

        ring.controller.stop("b")
        ring.run()
        val again: Intent = ring.sent().single()
        assertEquals("a", RingAlarmCodec.read(again)?.id)
        assertEquals(0, shadowOf(service).stopSelfId, "nothing may be released before a newer start arrives")

        ring.deliver(again)

        assertEquals(2, shadowOf(service).stopSelfId)
        assertEquals(listOf("a"), ring.controller.ringing.value.map { it.id })
    }

    @Test
    fun anIntentOvertakenByASecondEndIsReleasedToo() = runTest {
        val ring = RingHarness(this)
        ring.ring(alarm("a"))
        ring.ring(alarm("b"))
        val service: AlarmRingService = ring.ring(alarm("c"))
        ring.sent()
        ring.controller.stop("c")
        ring.run()
        val first: List<Intent> = ring.sent()
        ring.controller.stop("b")
        ring.run()
        val second: List<Intent> = ring.sent()

        (first + second).forEach { ring.deliver(it) }
        val third: List<Intent> = ring.sent()
        third.forEach { ring.deliver(it) }

        assertEquals(listOf("a"), third.map { RingAlarmCodec.read(it)?.id }.distinct())
        assertEquals(emptyList(), ring.sent(), "an intent of a ringing alarm starts no further round")
        // Starts 1-3, then a (4), b (5) and a (6): b's is the last stale one.
        assertEquals(5, shadowOf(service).stopSelfId, "every intent of b is released")
    }

    @Test
    fun aRestartedProcessRingsAgainWhatItsStartIntentCarries() = runTest {
        val dead = RingHarness(this)
        dead.fire()
        val intent: Intent = dead.sent().single()
        RingingDispatch.reset()

        val ring = RingHarness(this)
        ring.deliver(intent)

        assertEquals(listOf("a"), ring.controller.ringing.value.map { it.id })
        assertIs<AlarmRingingEvent.Started>(ring.events.single())
        assertEquals("title", ring.front().title())
        assertEquals(listOf("stop", "snooze"), ring.front().buttons())
        assertEquals(1, ring.players.playing.size)
    }

    @Test
    fun aStartIntentOfAnAlarmEndedInThisProcessRingsNothing() = runTest {
        val ring = RingHarness(this)
        ring.fire()
        val intent: Intent = ring.sent().single()
        ring.controller.stop("a")

        val service: AlarmRingService = ring.deliver(intent)

        assertEquals(emptyList(), ring.controller.ringing.value)
        assertEquals(emptyList(), ring.players.opened)
        assertTrue(shadowOf(service).isForegroundStopped)
        assertEquals(1, shadowOf(service).stopSelfId)
    }

    @Test
    fun aStartWithoutAConfiguredRingingIsAnsweredAndStopped() = runTest {
        val ring = RingHarness(this)
        ring.fire()
        val intent: Intent = ring.sent().single()
        RingingDispatch.reset()

        val service: AlarmRingService = ring.deliver(intent)

        assertTrue(shadowOf(service).isForegroundStopped)
        assertEquals(1, shadowOf(service).stopSelfId)
    }

    @Test
    fun aForegroundStartRefusedInTheServiceLeavesTheFallbackNotification() = runTest {
        val ring = RingHarness(this)
        ring.fire()
        val intent: Intent = ring.sent().single()
        val service: AlarmRingService =
            org.robolectric.Robolectric.buildService(AlarmRingService::class.java).create().get()
        shadowOf(service).setThrowInStartForeground(SecurityException("no"))

        service.onStartCommand(intent, 0, 1)
        ring.run()

        val shown: Notification = assertNotNull(ring.posted("a"))
        assertTrue(shown.onChannel(FALLBACK_CHANNEL))
        assertTrue(shown.flags and Notification.FLAG_INSISTENT != 0)
        assertEquals(emptyList(), ring.players.opened)
        assertTrue(assertIs<AlarmRingingEvent.Degraded>(ring.events.last()).onlyNotification)
        assertEquals(1, shadowOf(service).stopSelfId)
    }

    @Test
    fun aServiceStartedForAnotherAlarmTakesOverAFallback() = runTest {
        val ring = RingHarness(this)
        ring.presented = { presentation().copy(title = it.id) }
        ring.context.refusal = IllegalStateException("not allowed")
        ring.fire(alarm("a"))
        ring.context.refusal = null

        ring.ring(alarm("b"))

        val older: Notification = assertNotNull(ring.posted("a"))
        assertTrue(older.onChannel(CHANNEL))
        assertEquals(0, older.flags and Notification.FLAG_INSISTENT)
        assertEquals(emptySet(), ring.controller.fallbacks.value)
    }

    @Test
    fun aSwipedNotificationComesBack() = runTest {
        val ring = RingHarness(this)
        ring.presented = { presentation().copy(title = it.id) }
        val service: AlarmRingService = ring.ring(alarm("a"))
        ring.ring(alarm("b"))
        val older: Notification = assertNotNull(ring.posted("a"))
        ring.notifications.cancel("a", NOTIFICATION_ID)

        ring.send(older.deleteIntent)

        assertEquals("a", ring.posted("a")?.title())
        val front: Notification = ring.front()
        service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
        ring.send(front.deleteIntent)
        assertFalse(ring.front() === front, "the service posts its own notification again")
        assertEquals("b", ring.front().title())
    }

    @Test
    fun aSnoozeThatCannotBeArmedKeepsRingingAndSaysSo() = runTest {
        val ring = RingHarness(this)
        ring.ring()
        val failed = AlarmScheduleResult.Failed(AlarmFailure.PlatformError("cap"))
        ring.scheduler.resultFor = { failed }

        ring.press(ring.front(), "snooze")

        assertEquals(1, ring.players.playing.size)
        assertEquals(listOf("a"), ring.controller.ringing.value.map { it.id })
        assertEquals(AlarmRingingEvent.SnoozeRefused("a", failed), ring.events.last())
    }

    @Test
    fun theSnoozedEventCarriesTheAlarmAsArmed() = runTest {
        val ring = RingHarness(this)
        ring.ring()

        assertTrue(ring.controller.snooze("a"))
        ring.run()

        val snoozed: AlarmRingingEvent.Snoozed = assertIs<AlarmRingingEvent.Snoozed>(ring.events.last())
        assertEquals(ring.scheduler.armed.single(), snoozed.snooze)
        assertEquals("a", ring.controller.originalOf(snoozed.snooze).id)
        assertEquals(mapOf("k" to "v"), ring.controller.originalOf(snoozed.snooze).payload)
        assertEquals(300_000L, snoozed.untilEpochMillis)
    }

    @Test
    fun theFiredSnoozeRingsUnderTheAlarmId() = runTest {
        val ring = RingHarness(this)
        ring.ring()
        ring.controller.snooze("a")
        ring.run()

        ring.ring(ring.scheduler.armed.single())

        assertEquals(listOf("a"), ring.controller.ringing.value.map { it.id })
    }

    @Test
    fun theTextsAreTheOnesOfTheMomentTheAlarmFires() = runTest {
        val ring = RingHarness(this)
        var language = "en"
        ring.presented = { presentation().copy(title = language) }
        language = "fr"

        ring.ring()

        assertEquals("fr", ring.front().title())
    }

    @Test
    fun aThrowingResolverStillRingsAndATouchStops() = runTest {
        val ring = RingHarness(this)
        ring.presented = { error("no text") }

        ring.ring()

        val shown: Notification = ring.front()
        assertEquals("title", shown.title())
        assertEquals(emptyList(), shown.buttons())
        assertEquals(1, ring.players.playing.size)

        ring.send(shown.contentIntent)

        assertEquals(emptyList(), ring.controller.ringing.value)
        assertEquals(emptyList(), ring.players.playing)
    }

    @Test
    fun onlyTheNewestAlarmTakesTheScreenAndOnlyWhenItHasOne() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val screen: PendingIntent =
            PendingIntent.getActivity(app, 1, Intent("screen").setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE)
        val ring = RingHarness(this)
        ring.presented = {
            if (it.id == "plain") {
                options(AndroidRingOptions(screen = RingScreen.None))
            } else {
                options(AndroidRingOptions(screen = RingScreen.Custom(screen)))
            }
        }
        ring.ring(alarm("a"))
        assertEquals(screen, ring.front().fullScreenIntent)
        assertEquals(screen, ring.front().contentIntent)

        ring.ring(alarm("b"))
        assertNull(ring.posted("a")?.fullScreenIntent)
        assertEquals(screen, ring.posted("a")?.contentIntent)

        ring.ring(alarm("plain"))
        assertNull(ring.front().fullScreenIntent)
    }

    @Test
    fun aSoundThatCannotBePlayedGivesWayToTheNext() = runTest {
        val ring = RingHarness(this)
        ring.presented = { options(AndroidRingOptions(sound = RingSound.FromUri(appSound))) }
        ring.players.playable = { it == RingSource.Tone }

        ring.ring()

        assertEquals(RingSource.Media(appSound), ring.players.tried.first())
        assertEquals(RingSource.Tone, ring.players.playing.single().source)
        assertEquals(ring.players.tried.distinct(), ring.players.tried)
    }

    @Test
    fun aSoundThatFailsLaterGivesWayToTheNextAndOnlyOnce() = runTest {
        val ring = RingHarness(this)
        ring.presented = { options(AndroidRingOptions(sound = RingSound.FromUri(appSound))) }
        ring.ring()
        val first: FakePlayback = ring.players.playing.single()

        first.fail()
        first.fail()

        assertTrue(first.released)
        assertEquals(2, ring.players.opened.size)
        assertEquals(1, ring.players.playing.size)
    }

    @Test
    fun aCallMakesTheAlarmQuieter() = runTest {
        val audio = RuntimeEnvironment.getApplication().getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.mode = AudioManager.MODE_IN_CALL
        val ring = RingHarness(this)

        ring.ring()

        assertEquals(RingAudio.IN_CALL_VOLUME, ring.players.playing.single().level)
        audio.mode = AudioManager.MODE_NORMAL
    }

    @Test
    fun theSoundFadesInToFullVolume() = runTest {
        val ring = RingHarness(this)
        ring.presented = { options(AndroidRingOptions(fadeIn = 20.seconds)) }
        ring.ring()
        val playback: FakePlayback = ring.players.playing.single()
        assertEquals(0.05f, playback.level)

        advanceTimeBy(10.seconds)
        ring.run()
        assertEquals(0.55f, playback.level)

        advanceTimeBy(10.seconds)
        ring.run()
        assertEquals(1f, playback.level)
    }

    @Test
    fun withoutWakeLockAndVibratePermissionsItRingsWithoutThem() = runTest {
        forbid(android.Manifest.permission.WAKE_LOCK)
        forbid(android.Manifest.permission.VIBRATE)
        val ring = RingHarness(this)

        ring.ring()

        assertNull(ShadowPowerManager.getLatestWakeLock())
        assertFalse(shadowOf(vibrator).isVibrating)
        assertEquals(1, ring.players.playing.size)
        assertEquals(
            setOf(RingingProblem.VibratePermission, RingingProblem.WakeLockPermission),
            assertIs<AlarmRingingEvent.Degraded>(ring.events.last()).problems,
        )
    }

    @Test
    fun aStopLimitEndsTheRingAndTheService() = runTest {
        val ring = RingHarness(this)
        ring.presented = { options(AndroidRingOptions(limit = RingLimit(2.minutes))) }
        val service: AlarmRingService = ring.ring()

        advanceTimeBy(2.minutes + 1.seconds)
        ring.run()

        assertEquals(emptyList(), ring.players.playing)
        assertTrue(shadowOf(service).isForegroundStopped)
        assertEquals(AlarmStopReason.Limit, assertIs<AlarmRingingEvent.Stopped>(ring.events.last()).by)
    }

    @Test
    fun aSnoozeLimitSnoozes() = runTest {
        val ring = RingHarness(this)
        ring.presented = { options(AndroidRingOptions(limit = RingLimit(1.minutes, RingLimitAction.Snooze))) }
        ring.ring()

        advanceTimeBy(1.minutes + 1.seconds)
        ring.run()

        assertIs<AlarmRingingEvent.Snoozed>(ring.events.last())
        assertEquals(listOf("a#snooze"), ring.scheduler.armed.map { it.id })
        assertEquals(emptyList(), ring.players.playing)
    }

    @Test
    fun aListenerThatThrowsGetsTheLaterEventsStill() = runTest {
        val ring = RingHarness(this)
        ring.listening = { error("listener") }
        ring.ring()

        ring.controller.stop("a")
        ring.run()

        assertEquals(2, ring.events.size)
    }

    @Test
    fun aListenerIsNotToldTwiceOfAStop() = runTest {
        val ring = RingHarness(this)
        ring.ring()
        val shown: Notification = ring.front()

        ring.press(shown, "stop")
        ring.press(shown, "stop")

        assertEquals(1, ring.events.filterIsInstance<AlarmRingingEvent.Stopped>().size)
        assertEquals(AlarmStopReason.Button, assertIs<AlarmRingingEvent.Stopped>(ring.events.last()).by)
    }
}
