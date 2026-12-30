package io.github.jamal_wia.kmptoolkit.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/**
 * Boundary inputs of the Android scheduler: a huge id or a huge payload is armed and delivered intact, and
 * fire times at the extremes of `Long` are armed as given.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidAlarmSchedulerScaleAdversarialTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val shadowAlarmManager: ShadowAlarmManager =
        shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
    private val keys: AlarmIntentKeys = AlarmIntentKeys.from(AlarmSchedulerConfig(), context.packageName)

    @Before
    fun setUp() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
    }

    @After
    fun tearDown() {
        AlarmDispatch.reset()
    }

    private fun alarm(id: String, title: String, at: Long = 5_000L, payload: Map<String, String> = emptyMap()): ScheduledAlarm =
        ScheduledAlarm(
            id = id,
            type = "T",
            fireAtEpochMillis = at,
            notification = AlarmNotification(title = title, body = "b", channelId = "c"),
            payload = payload,
        )

    private fun occupiedSlots(id: String): Int = (0 until AlarmIntents.SLOT_COUNT).count { slot: Int ->
        PendingIntent.getBroadcast(
            context, AlarmIntents.requestCode(id, slot), AlarmIntents.cancelIntent(context, id, keys),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
        ) != null
    }

    @Test
    fun `an id of a hundred thousand characters and a payload of twenty thousand entries are armed and delivered intact`() = runBlocking {
        withTimeout(WALL_CLOCK_BOUND_MS) {
            val scheduler: AlarmScheduler = AndroidAlarmScheduler(context, keys)
            val hugeId: String = "x".repeat(100_000) + "-end"
            val payload: Map<String, String> = (0 until 20_000).associate { "k$it" to "v".repeat(it % 7) + it }
            assertEquals(AlarmScheduleResult.Exact, scheduler.schedule(alarm(hugeId, "t".repeat(500_000), payload = payload)))

            val armed: ScheduledAlarm = assertNotNull(
                AlarmIntents.fromIntent(shadowOf(shadowAlarmManager.scheduledAlarms.single().operation).savedIntent, keys),
            )
            assertEquals(hugeId, armed.id)
            assertEquals(500_000, armed.notification.title.length)
            assertEquals(payload, armed.payload)

            // A replacement, then a cancel, with the same huge id: one alarm, then none.
            scheduler.schedule(alarm(hugeId, "second", payload = emptyMap()))
            assertEquals(1, shadowAlarmManager.scheduledAlarms.size)
            scheduler.cancel(hugeId)
            assertEquals(0, shadowAlarmManager.scheduledAlarms.size)
            assertEquals(0, occupiedSlots(hugeId))
        }
    }

    @Test
    fun `fire times at the extremes of Long are armed as given and never throw`() = runBlocking {
        val scheduler: AlarmScheduler = AndroidAlarmScheduler(context, keys)
        val times: List<Long> = listOf(Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE, Long.MAX_VALUE - 1)
        times.forEachIndexed { index: Int, at: Long ->
            val result: AlarmScheduleResult = scheduler.schedule(alarm("t-$index", "x", at = at))
            assertEquals(AlarmScheduleResult.Exact, result, "fire time $at")
        }
        assertEquals(times.toSet(), shadowAlarmManager.scheduledAlarms.map { it.triggerAtMs }.toSet())
        scheduler.cancelAll(times.indices.map { "t-$it" })
        assertEquals(0, shadowAlarmManager.scheduledAlarms.size)
    }

    private companion object {
        const val WALL_CLOCK_BOUND_MS: Long = 150_000L
    }
}
