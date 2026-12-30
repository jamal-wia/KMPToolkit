package io.github.jamal_wia.kmptoolkit.scheduler

import android.app.Activity
import android.app.AlarmManager
import android.content.Context
import android.content.ContextWrapper
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/**
 * Round 18 (leaks): the retention claims of the Android scheduler, checked with weak references. 04-api-reference: "Only `context.applicationContext` is retained, so passing an
 * `Activity` leaks nothing"; "Creating a second scheduler with different handlers replaces the first
 * registration" (the first handlers are not kept); and a scheduler is collectable once the app drops it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidAlarmSchedulerLeaksAdversarialTest {

    private val app: Context = RuntimeEnvironment.getApplication()
    private val alarmManager: AlarmManager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    /** Stands for an Activity: not the application context, and nothing but this test may keep it. */
    private class UiContext(base: Context) : ContextWrapper(base)

    private class Counting(override val type: String, val fired: AtomicInteger = AtomicInteger()) : AlarmHandler {
        override suspend fun onFire(alarm: ScheduledAlarm) {
            fired.incrementAndGet()
        }
    }

    @Before
    fun grant() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
    }

    @After
    fun reset() {
        AlarmDispatch.reset()
    }

    private fun gone(reference: WeakReference<*>): Boolean {
        repeat(60) {
            System.gc()
            @Suppress("DEPRECATION")
            System.runFinalization()
            if (reference.get() == null) return true
            val ballast: Array<ByteArray> = Array(64) { ByteArray(256 * 1024) }
            assertNotNull(ballast)
            Thread.sleep(25)
        }
        return reference.get() == null
    }

    private fun alarm(i: Int, id: String = "id${i % 30}"): ScheduledAlarm = ScheduledAlarm(
        id = id,
        type = "T",
        fireAtEpochMillis = 1_900_000_000_000L + i,
        notification = AlarmNotification("t$i", "b$i", "c"),
        payload = mapOf("n" to "$i"),
    )

    @Test
    fun `an activity style context is retained by neither factory overload nor by a schedule and a cancel`() {
        fun exercise(withProvider: Boolean): Pair<WeakReference<UiContext>, AlarmScheduler> {
            val ui = UiContext(app)
            val scheduler: AlarmScheduler =
                if (withProvider) createAlarmScheduler(ui, handlerProvider = { emptyList() }) else createAlarmScheduler(ui)
            runBlocking {
                scheduler.schedule(alarm(0))
                scheduler.cancel("id0")
                scheduler.schedule(alarm(1))
                scheduler.cancelAll(listOf("id1"))
            }
            return WeakReference(ui) to scheduler
        }
        for (withProvider: Boolean in listOf(false, true)) {
            val (reference, scheduler) = exercise(withProvider)
            assertTrue(gone(reference), "the activity style context is still reachable (provider overload: $withProvider)")
            assertEquals(AlarmScheduleResult.Exact, runBlocking { scheduler.schedule(alarm(1, "after")) })
        }
    }

    @Test
    fun `a destroyed real activity given to the factory is not retained`() {
        fun open(): WeakReference<Activity> {
            val controller = Robolectric.buildActivity(Activity::class.java).setup()
            val reference = WeakReference(controller.get())
            controller.pause().stop().destroy()
            return reference
        }
        val controlCollectable: Boolean = gone(open())

        fun exercise(): Pair<WeakReference<Activity>, AlarmScheduler> {
            val controller = Robolectric.buildActivity(Activity::class.java).setup()
            val scheduler: AlarmScheduler = createAlarmScheduler(controller.get())
            runBlocking { scheduler.schedule(alarm(0)) }
            val reference = WeakReference(controller.get())
            controller.pause().stop().destroy()
            return reference to scheduler
        }
        val (reference, scheduler) = exercise()
        if (controlCollectable) assertTrue(gone(reference), "an activity given to createAlarmScheduler stays reachable")
        assertEquals(AlarmScheduleResult.Exact, runBlocking { scheduler.schedule(alarm(1, "after")) })
    }

    @Test
    fun `creating another scheduler releases the first registration and the handlers it held`() {
        fun first(): WeakReference<Counting> {
            val handler = Counting("T")
            createAlarmScheduler(app, listOf(handler))
            return WeakReference(handler)
        }
        fun firstProvided(): WeakReference<Counting> {
            val handler = Counting("T")
            val captured: List<AlarmHandler> = listOf(handler)
            createAlarmScheduler(app, handlerProvider = { captured })
            return WeakReference(handler)
        }
        val listed: WeakReference<Counting> = first()
        // Still registered: the process-wide registration is the one documented holder.
        assertNotNull(AlarmDispatch.current())
        createAlarmScheduler(app, listOf(Counting("OTHER")))
        assertTrue(gone(listed), "the handlers of a replaced registration are still reachable")

        val provided: WeakReference<Counting> = firstProvided()
        createAlarmScheduler(app, listOf(Counting("OTHER")))
        assertTrue(gone(provided), "the provider of a replaced registration is still reachable")
    }

    @Test
    fun `a scheduler is collectable once dropped even with alarms armed`() {
        fun use(): WeakReference<AlarmScheduler> {
            val scheduler: AlarmScheduler = createAlarmScheduler(app)
            runBlocking { scheduler.schedule(alarm(0)) }
            return WeakReference(scheduler)
        }
        val reference: WeakReference<AlarmScheduler> = use()
        assertTrue(gone(reference), "a dropped scheduler is held by something process wide")
        // The armed alarms outlive it, which is the point of an alarm: the next scheduler can still cancel them.
        val next: AlarmScheduler = createAlarmScheduler(app)
        runBlocking { next.cancelAll(listOf("id0")) }
        assertEquals(0, shadowOf(alarmManager).scheduledAlarms.size)
    }
}
