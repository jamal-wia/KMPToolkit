package io.github.jamal_wia.kmptoolkit.scheduler

import android.app.AlarmManager
import android.content.Context
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/**
 * Process death, many callers and robustness of the Android scheduler and its receiver.
 *
 * `ShadowAlarmManager` stands in for the OS, which keeps its alarms when the process dies; the
 * process-wide handler registration is what a new process would not have, so it is reset to model the
 * death. Every wait is bounded and every thread is joined with a timeout.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidAlarmSchedulerAdversarialTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val shadowAlarmManager: ShadowAlarmManager =
        shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
    private val keys: AlarmIntentKeys = AlarmIntentKeys.from(AlarmSchedulerConfig(), context.packageName)

    @Before
    fun grantExactAlarms() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
    }

    @After
    fun clearRegistration() {
        AlarmDispatch.reset()
    }

    private class CountingHandler(override val type: String) : AlarmHandler {
        val fired: AtomicInteger = AtomicInteger()
        val last: AtomicReference<ScheduledAlarm?> = AtomicReference(null)
        val latch: CountDownLatch = CountDownLatch(1)

        override suspend fun onFire(alarm: ScheduledAlarm) {
            last.set(alarm)
            fired.incrementAndGet()
            latch.countDown()
        }
    }

    private fun alarm(
        id: String = "a",
        type: String = "REMINDER",
        fireAt: Long = 10_000L,
        title: String = "t",
        payload: Map<String, String> = emptyMap(),
    ): ScheduledAlarm = ScheduledAlarm(
        id = id,
        type = type,
        fireAtEpochMillis = fireAt,
        notification = AlarmNotification(title = title, body = "b", channelId = "chan"),
        payload = payload,
    )

    private fun armedAlarms(): List<ScheduledAlarm> = shadowAlarmManager.scheduledAlarms.map { armed: ShadowAlarmManager.ScheduledAlarm ->
        assertNotNull(AlarmIntents.fromIntent(shadowOf(armed.operation).savedIntent, keys))
    }

    private fun threadDump(): String = Thread.getAllStackTraces().entries
        .filter { (thread: Thread, _) -> thread.name.startsWith("kmptoolkit-") || thread.name == "main" || thread.name.startsWith("DefaultDispatcher") }
        .joinToString("\n") { (thread: Thread, stack: Array<StackTraceElement>) -> "${thread.name}: ${stack.take(8).joinToString(" <- ")}" }

    /** Fires the operation the OS holds for the first armed alarm, as the OS would after a restart. */
    private fun fireArmed(index: Int = 0) {
        val operation = shadowAlarmManager.scheduledAlarms[index].operation
        AlarmReceiver().onReceive(context, shadowOf(operation).savedIntent)
    }

    // --- process death ---------------------------------------------------------------------------

    @Test
    fun `an alarm armed by a dead process is dropped before the new scheduler exists and delivered to the new handler after`() {
        val deadHandler = CountingHandler("REMINDER")
        val dead: AlarmScheduler = createAlarmScheduler(context, handlers = listOf(deadHandler))
        runBlocking { dead.schedule(alarm(payload = mapOf("k" to "v"))) }
        AlarmDispatch.reset()

        fireArmed()
        assertTrue(!deadHandler.latch.await(SETTLE_MILLIS, TimeUnit.MILLISECONDS), "a handler of the dead process was invoked")

        val rebornHandler = CountingHandler("REMINDER")
        createAlarmScheduler(context, handlers = listOf(rebornHandler))
        fireArmed()

        assertTrue(rebornHandler.latch.await(WAIT_SECONDS, TimeUnit.SECONDS), "the new handler never received the alarm the OS kept")
        assertEquals(alarm(payload = mapOf("k" to "v")), rebornHandler.last.get())
        assertEquals(0, deadHandler.fired.get())
        assertEquals(1, shadowAlarmManager.scheduledAlarms.size, "the OS keeps the alarm until it is cancelled or replaced")
    }

    @Test
    fun `a new scheduler can cancel and replace the alarm the dead one armed`() {
        val dead: AlarmScheduler = createAlarmScheduler(context)
        runBlocking { dead.schedule(alarm(title = "old")) }
        AlarmDispatch.reset()
        val reborn: AlarmScheduler = createAlarmScheduler(context)

        runBlocking { reborn.schedule(alarm(title = "new", fireAt = 20_000L)) }
        assertEquals(listOf("new"), armedAlarms().map { it.notification.title }, "replacement must not stack")

        runBlocking { reborn.cancel("a") }
        assertEquals(0, shadowAlarmManager.scheduledAlarms.size)
    }

    // --- robustness ----------------------------------------------------------------------------

    @Test
    fun `a handler that throws reaches the process-crash path and does not stop a later alarm`() {
        val crashed = CountDownLatch(1)
        val cause: AtomicReference<Throwable?> = AtomicReference(null)
        val good = CountingHandler("GOOD")
        AlarmDispatch.install(keys, listOf(
            object : AlarmHandler {
                override val type: String = "BAD"
                override suspend fun onFire(alarm: ScheduledAlarm) = throw IllegalStateException("handler failure")
            },
            good,
        ))
        val previous: Thread.UncaughtExceptionHandler? = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error: Throwable -> cause.set(error); crashed.countDown() }
        try {
            AlarmReceiver().onReceive(context, AlarmIntents.toIntent(context, alarm(type = "BAD"), keys))
            assertTrue(crashed.await(WAIT_SECONDS, TimeUnit.SECONDS), "an exception escaping onFire did not reach the uncaught handler")
            assertEquals("handler failure", cause.get()?.message)

            AlarmReceiver().onReceive(context, AlarmIntents.toIntent(context, alarm(type = "GOOD"), keys))
            assertTrue(good.latch.await(WAIT_SECONDS, TimeUnit.SECONDS), "a later alarm was not delivered")
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test
    fun `ids that look alike stay distinct alarms and each cancels alone`() {
        val ids: List<String> = listOf(
            "a/b", "a%2Fb", "a%252Fb", "a b", "a+b", "A", "a", "a?b#c", "a:b", "..", ".", "a/../b", "日本語",
            "😀", " lead", "trail ", "x".repeat(300), "a\nb", "a\u0000b",
        )
        val scheduler: AlarmScheduler = createAlarmScheduler(context)
        ids.forEach { id: String -> runBlocking { scheduler.schedule(alarm(id = id, title = id)) } }

        assertEquals(ids.size, shadowAlarmManager.scheduledAlarms.size, "two of the ids collapsed into one alarm")
        assertEquals(ids.toSet(), armedAlarms().map { it.id }.toSet())
        val remaining: MutableList<String> = ids.toMutableList()
        ids.forEach { id: String ->
            runBlocking { scheduler.cancel(id) }
            remaining -= id
            assertEquals(remaining.toSet(), armedAlarms().map { it.id }.toSet(), "cancelling '$id' removed the wrong alarm")
        }
    }

    @Test
    fun `a large unicode payload survives the intent round trip`() {
        val payload: Map<String, String> = buildMap {
            repeat(300) { index: Int -> put("k$index é😀", "v".repeat(index % 7) + "日") }
            put("", "empty key")
            put("empty value", "")
            put("kmptoolkit_alarm_title", "a payload key shaped like an extra")
        }
        val original: ScheduledAlarm = alarm(title = "😀 title", payload = payload)

        val roundTrip: ScheduledAlarm? = AlarmIntents.fromIntent(AlarmIntents.toIntent(context, original, keys), keys)

        assertEquals(original, roundTrip)
        assertNull(AlarmIntents.fromIntent(android.content.Intent(), keys))
    }

    @Test
    fun `a slow handler does not stop a later alarm from being delivered`() {
        val release = CountDownLatch(1)
        val late = CountingHandler("LATE")
        AlarmDispatch.install(keys, listOf(
            object : AlarmHandler {
                override val type: String = "SLOW"
                override suspend fun onFire(alarm: ScheduledAlarm) {
                    release.await(WAIT_SECONDS * 4, TimeUnit.SECONDS)
                }
            },
            late,
        ))
        AlarmReceiver().onReceive(context, AlarmIntents.toIntent(context, alarm(id = "slow", type = "SLOW"), keys))

        AlarmReceiver().onReceive(context, AlarmIntents.toIntent(context, alarm(id = "late", type = "LATE"), keys))

        try {
            assertTrue(late.latch.await(WAIT_SECONDS * 2, TimeUnit.SECONDS), "the later alarm starved behind a slow handler\n" + threadDump())
        } finally {
            release.countDown()
        }
    }

    private companion object {
        const val WAIT_SECONDS: Long = 5L
        const val SETTLE_MILLIS: Long = 300L
    }
}
