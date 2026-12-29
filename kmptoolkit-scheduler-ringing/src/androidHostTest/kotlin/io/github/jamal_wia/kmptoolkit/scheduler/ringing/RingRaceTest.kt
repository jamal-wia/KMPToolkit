package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmHandler
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import io.github.jamal_wia.kmptoolkit.scheduler.createAlarmScheduler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Changes of one alarm that arrive while another one of the same id is on its way. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [FullScreenShadowNotificationManager::class, RecordingShadowService::class])
class RingRaceTest {

    @Before
    fun grant() {
        allow()
    }

    @After
    fun reset() {
        FullScreenShadowNotificationManager.onCancel.clear()
        RingingDispatch.reset()
    }

    private fun limited(action: RingLimitAction = RingLimitAction.Stop): RingPresentation = RingPresentation(
        title = "title",
        stopLabel = "stop",
        snooze = RingSnooze("snooze", 5.minutes),
        platform = AndroidRingOptions(limit = RingLimit(10.minutes, action)),
    )

    /** What the system sends for [intent] now; a later post rewrites the PendingIntent's own extras. */
    private fun captured(intent: PendingIntent): Intent = Intent(shadowOf(intent).savedIntent)

    private fun RingHarness.deliverAction(intent: Intent) {
        RingActionReceiver().onReceive(app, intent)
        run()
    }

    private fun RingHarness.ringingIds(): List<String> = controller.ringing.value.map { it.id }

    private fun RingHarness.eventNames(): List<String?> = events.map { it::class.simpleName }

    @Test
    fun anAnswerToAnOldOccurrenceLeavesTheNewOneRinging() = runTest {
        for (button: String in listOf("dismissal", "stop", "snooze")) {
            val ring = RingHarness(this)
            ring.presented = { limited() }
            ring.context.refusal = SecurityException("no")
            ring.fire(alarm("a", fireAt = 1_000L))
            val first: Notification = assertNotNull(ring.posted("a"))
            val old: Intent = captured(
                if (button == "dismissal") first.deleteIntent
                else first.actions.single { it.title.toString() == button }.actionIntent,
            )
            advanceTimeBy(5.minutes)
            ring.fire(alarm("a", fireAt = 2_000L))
            advanceTimeBy(6.minutes)

            ring.deliverAction(old)

            assertEquals(listOf("a"), ring.ringingIds(), button)
            assertNotNull(ring.posted("a"), button)
            assertEquals(emptyList(), ring.scheduler.armed, button)
            assertEquals(listOf("Started", "Degraded", "Degraded"), ring.eventNames(), button)
            ring.controller.cancel("a")
            ring.run()
        }
    }

    @Test
    fun aTakeoverOfAnOldOccurrenceDoesNotLimitTheNewOne() = runTest {
        val ring = RingHarness(this)
        ring.presented = { if (it.fireAtEpochMillis == 1_000L) limited() else presentation() }
        ring.fire(alarm("a", fireAt = 1_000L))
        val old: Ring = ring.controller.core.ringing.value.rings.single()
        ring.fire(alarm("a", fireAt = 2_000L))

        ring.controller.takenOver(old)
        advanceTimeBy(11.minutes)
        ring.run()

        assertEquals(listOf("a"), ring.ringingIds())
    }

    @Test
    fun aRunningServiceDoesNotHoldTheBroadcastForTheListener() = runTest {
        val ring = RingHarness(this)
        ring.listening = { awaitCancellation() }
        ring.ring(alarm("a"))
        ring.fire(alarm("b"))
        assertEquals(0L, currentTime)

        ring.controller.onAction(RingIntents.ACTION_STOP, alarm("a"), ofThisProcess = true)

        assertEquals(0L, currentTime)
        assertEquals(listOf("b"), ring.ringingIds())
    }

    @Test
    fun withoutAServiceTheBroadcastWaitsForTheListener() = runTest {
        val ring = RingHarness(this)
        ring.listening = { awaitCancellation() }
        ring.context.refusal = SecurityException("no")

        ring.fire(alarm("a"))

        assertEquals(5.seconds.inWholeMilliseconds, currentTime)
    }

    /** Fires the id again from inside the removal of its notification, then expects it to be shown. */
    private fun RingHarness.fireAgainWhileRemoving(id: String) {
        FullScreenShadowNotificationManager.onCancel[id] = {
            CoroutineScope(Dispatchers.Unconfined).launch { fire(alarm(id, fireAt = 2_000L)) }
        }
    }

    private fun RingHarness.assertRingsAgain() {
        run()
        assertEquals(listOf("a"), ringingIds())
        assertNotNull(posted("a"))
        assertEquals(listOf("Started", "Degraded", "Stopped", "Started", "Degraded"), eventNames())
    }

    private suspend fun RingHarness.fallbackRing() {
        context.refusal = SecurityException("no")
        fire(alarm("a"))
        run()
    }

    @Test
    fun cleaningUpAStoppedRingDoesNotSilenceTheNextOne() = runTest {
        val ring = RingHarness(this)
        ring.fallbackRing()
        ring.fireAgainWhileRemoving("a")

        ring.controller.stop("a")

        ring.assertRingsAgain()
    }

    @Test
    fun cleaningUpACancelledRingDoesNotSilenceTheNextOne() = runTest {
        val ring = RingHarness(this)
        ring.fallbackRing()
        ring.fireAgainWhileRemoving("a")

        ring.controller.cancel("a")

        ring.assertRingsAgain()
    }

    @Test
    fun cleaningUpAfterALimitDoesNotSilenceTheNextOne() = runTest {
        val ring = RingHarness(this)
        ring.presented = { limited() }
        ring.fallbackRing()
        ring.fireAgainWhileRemoving("a")

        advanceTimeBy(10.minutes + 1.seconds)

        ring.assertRingsAgain()
    }

    @Test
    fun aCancelRightAfterTheStartIsToldAfterIt() = runTest {
        val ring = RingHarness(this)
        val watching = CoroutineScope(Dispatchers.Unconfined)
        var cancelled = false
        watching.launch {
            ring.controller.ringing.collect { rings ->
                if (rings.isEmpty() || cancelled) return@collect
                cancelled = true
                watching.launch { ring.controller.cancel("a") }
            }
        }

        ring.fire(alarm("a"))
        ring.run()

        assertEquals(listOf("Started", "Stopped"), ring.eventNames())
    }

    @Test
    fun anAlarmThatEndsAndRingsAgainBeforeTheServiceLooksIsShownAgain() = runTest {
        val ring = RingHarness(this)
        ring.ring(alarm("a"))
        ring.fire(alarm("b"))
        ring.deliver(ring.sent().single())
        assertNotNull(ring.posted("b"))

        ring.controller.stop("b")
        ring.fire(alarm("b"))
        ring.run()

        assertNotNull(ring.posted("b"))
    }

    @Test
    fun anAlarmThatJoinsWhileTheServiceQuitsStillRings() = runTest {
        val ring = RingHarness(this)
        ring.ring(alarm("a"))
        ring.fire(alarm("b"))
        ring.deliver(ring.sent().single())
        ring.context.refusal = SecurityException("no")
        ring.controller.stop("a")
        ring.controller.stop("b")
        // The service has read the empty list and is removing the later alarm's notification.
        FullScreenShadowNotificationManager.onCancel["b"] = {
            CoroutineScope(Dispatchers.Unconfined).launch { ring.fire(alarm("c")) }
        }

        ring.run()

        assertEquals(listOf("c"), ring.ringingIds())
        assertNotNull(ring.posted("c"))
    }

    @Test
    fun aStartOnItsWayIsNotTakenForNoneWithoutTheWakeLock() = runTest {
        forbid(Manifest.permission.WAKE_LOCK)
        val ring = RingHarness(this)
        ring.ring(alarm("a"))
        ring.fire(alarm("b"))
        ring.deliver(ring.sent().single())
        ring.controller.stop("a")
        ring.controller.stop("b")
        // Joins while the service quits; its start is accepted and not yet delivered.
        FullScreenShadowNotificationManager.onCancel["b"] = {
            CoroutineScope(Dispatchers.Unconfined).launch { ring.fire(alarm("c")) }
        }

        ring.run()

        assertNull(ring.posted("c"))
        assertEquals(
            emptyList(),
            ring.events.filterIsInstance<AlarmRingingEvent.Degraded>().filter { it.onlyNotification },
        )
        assertEquals(listOf("c"), ring.ringingIds())
    }

    @Test
    fun anAlarmCancelledWhileItsPresentationIsAskedThroughTheSchedulerDoesNotRing() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        val handled = CompletableDeferred<Unit>()
        lateinit var scheduler: AlarmScheduler
        val controller = RingController(
            context = app,
            scheduler = { scheduler },
            config = ringingConfig,
            presentations = {
                runBlocking { scheduler.cancel("a") }
                presentation()
            },
            listener = {},
        )
        val ringingHandler: AlarmHandler = controller.handler("wake")
        scheduler = createAlarmScheduler(
            app,
            handlers = listOf(
                object : AlarmHandler {
                    override val type: String = "wake"
                    override suspend fun onFire(alarm: ScheduledAlarm) {
                        ringingHandler.onFire(alarm)
                        handled.complete(Unit)
                    }
                },
            ),
        )
        scheduler.schedule(alarm("a"))
        val manager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val armed: PendingIntent = shadowOf(manager).scheduledAlarms.single().operation!!
        val broadcast: Intent = captured(armed)
        val receiver = Class.forName("io.github.jamal_wia.kmptoolkit.scheduler.AlarmReceiver")
            .getDeclaredConstructor()
            .apply { isAccessible = true }
            .newInstance() as BroadcastReceiver

        receiver.onReceive(app, broadcast)
        handled.await()

        assertEquals(emptyList(), controller.ringing.value)
    }
}
