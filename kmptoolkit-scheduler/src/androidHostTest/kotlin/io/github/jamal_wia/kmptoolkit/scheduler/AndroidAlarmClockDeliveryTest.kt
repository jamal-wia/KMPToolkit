package io.github.jamal_wia.kmptoolkit.scheduler

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAlarmManager

/**
 * `AlarmDelivery.AlarmClock` on Android: armed with `setAlarmClock` and the show intent, in the same
 * slots as a standard alarm, falling back or failing as asked when the exact-alarm access is missing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidAlarmClockDeliveryTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val alarmManager: AlarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val shadowAlarmManager: ShadowAlarmManager = shadowOf(alarmManager)
    private val keys: AlarmIntentKeys = AlarmIntentKeys.from(AlarmSchedulerConfig(), context.packageName)

    private val orStandard: AlarmDelivery = AlarmDelivery.AlarmClock(AlarmClockFallback.Standard)
    private val orFail: AlarmDelivery = AlarmDelivery.AlarmClock(AlarmClockFallback.Fail)

    @Before
    fun grant() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
    }

    @After
    fun reset() {
        AlarmDispatch.reset()
    }

    private fun alarm(delivery: AlarmDelivery, fireAt: Long = 10_000L): ScheduledAlarm = ScheduledAlarm(
        id = "a",
        type = "T",
        fireAtEpochMillis = fireAt,
        notification = AlarmNotification("t", "b", "c"),
        delivery = delivery,
    )

    private fun scheduler(resolver: AlarmShowIntentResolver? = null): AlarmScheduler =
        if (resolver == null) {
            createAlarmScheduler(context)
        } else {
            createAlarmScheduler(context, showIntentResolver = resolver)
        }

    private fun armed(): List<ShadowAlarmManager.ScheduledAlarm> = shadowAlarmManager.scheduledAlarms

    private fun showActivity(): PendingIntent = PendingIntent.getActivity(
        context, 7, Intent(context, Activity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun delivered(): ScheduledAlarm =
        assertNotNull(AlarmIntents.fromIntent(shadowOf(requireNotNull(armed().single().operation)).savedIntent, keys))

    @Config(sdk = [24, 31, 34])
    @Test
    fun `an alarm clock is armed with its time and the resolved show intent`() = runTest {
        val show: PendingIntent = showActivity()
        val asked: MutableList<ScheduledAlarm> = mutableListOf()

        val result: AlarmScheduleResult = scheduler { asked += it; show }.schedule(alarm(orStandard))

        assertEquals(AlarmScheduleResult.AlarmClock, result)
        val info: AlarmManager.AlarmClockInfo = assertNotNull(alarmManager.nextAlarmClock)
        assertEquals(10_000L, info.triggerTime)
        assertSame(show, info.showIntent)
        assertEquals(listOf(alarm(orStandard)), asked)
        assertEquals(alarm(orStandard), delivered())
    }

    @Test
    fun `a standard alarm is not an alarm clock and does not ask for a show intent`() = runTest {
        var asked = 0

        val result: AlarmScheduleResult = scheduler { asked++; null }.schedule(alarm(AlarmDelivery.Standard))

        assertEquals(AlarmScheduleResult.Exact, result)
        assertNull(alarmManager.nextAlarmClock)
        assertEquals(0, asked)
        val intent: Intent = shadowOf(requireNotNull(armed().single().operation)).savedIntent
        assertTrue(!intent.hasExtra("kmptoolkit_alarm_delivery"), "a standard alarm keeps the earlier wire format")
    }

    @Test
    fun `the default show intent opens the launcher activity immutably`() = runTest {
        val component = ComponentName(context.packageName, "com.example.LauncherActivity")
        val packageManager = shadowOf(context.packageManager)
        packageManager.addOrUpdateActivity(
            ActivityInfo().apply { name = component.className; packageName = component.packageName },
        )
        packageManager.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) },
        )

        scheduler().schedule(alarm(orStandard))

        val show: PendingIntent = assertNotNull(assertNotNull(alarmManager.nextAlarmClock).showIntent)
        assertTrue(shadowOf(show).isActivity)
        assertTrue(shadowOf(show).flags and PendingIntent.FLAG_IMMUTABLE != 0)
        assertEquals(component, shadowOf(show).savedIntent.component)
    }

    @Test
    fun `an app without a launcher activity arms the alarm clock with no show intent`() = runTest {
        val result: AlarmScheduleResult = scheduler().schedule(alarm(orStandard))

        assertEquals(AlarmScheduleResult.AlarmClock, result)
        assertNull(assertNotNull(alarmManager.nextAlarmClock).showIntent)
    }

    @Config(sdk = [24])
    @Test
    fun `below Android S there is no access to miss - an alarm clock is armed even with Fail`() = runTest {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)

        assertEquals(AlarmScheduleResult.AlarmClock, scheduler().schedule(alarm(orFail)))
        assertEquals(10_000L, alarmManager.nextAlarmClock?.triggerTime)
    }

    @Config(sdk = [31, 34])
    @Test
    fun `without exact access the standard fallback arms an inexact alarm`() = runTest {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)

        val result: AlarmScheduleResult = scheduler().schedule(alarm(orStandard))

        assertEquals(
            AlarmScheduleResult.FellBack(
                AlarmClockUnavailable.PermissionDenied,
                AlarmScheduleResult.Inexact(InexactReason.EXACT_ALARM_PERMISSION_MISSING),
            ),
            result,
        )
        assertNull(alarmManager.nextAlarmClock)
        assertEquals(alarm(orStandard), delivered(), "the delivery asked for survives the fallback")
    }

    @Config(sdk = [31, 34])
    @Test
    fun `without exact access Fail changes nothing`() = runTest {
        val scheduler: AlarmScheduler = scheduler()
        scheduler.schedule(alarm(AlarmDelivery.Standard, fireAt = 5_000L))
        ShadowAlarmManager.setCanScheduleExactAlarms(false)

        val result: AlarmScheduleResult = scheduler.schedule(alarm(orFail, fireAt = 20_000L))

        assertEquals(REFUSED, result)
        assertEquals(listOf(5_000L), armed().map { it.triggerAtTime })
        assertEquals(alarm(AlarmDelivery.Standard, fireAt = 5_000L), delivered())
    }

    @Config(sdk = [34], shadows = [ClockRevokedShadowAlarmManager::class])
    @Test
    fun `access revoked between the check and the call falls back`() = runTest {
        val result: AlarmScheduleResult = scheduler().schedule(alarm(orStandard))

        assertEquals(
            AlarmScheduleResult.FellBack(
                AlarmClockUnavailable.PermissionDenied,
                AlarmScheduleResult.Inexact(InexactReason.EXACT_ALARM_PERMISSION_REVOKED),
            ),
            result,
        )
        assertEquals(listOf(10_000L), armed().map { it.triggerAtTime })
    }

    @Config(sdk = [34], shadows = [ClockRevokedShadowAlarmManager::class])
    @Test
    fun `access revoked between the check and the call with Fail keeps the earlier alarm and no leftover slot`() =
        runTest {
            val scheduler: AlarmScheduler = scheduler()
            scheduler.schedule(alarm(AlarmDelivery.Standard, fireAt = 5_000L))

            // More attempts than the id has slots: a slot left behind would turn into a PlatformError.
            repeat(AlarmIntents.SLOT_COUNT + 1) {
                assertEquals(REFUSED, scheduler.schedule(alarm(orFail, fireAt = 20_000L)))
            }

            assertEquals(listOf(5_000L), armed().map { it.triggerAtTime })
            assertEquals(alarm(AlarmDelivery.Standard, fireAt = 5_000L), delivered())
        }

    @Config(sdk = [34], shadows = [ClockLimitShadowAlarmManager::class])
    @Test
    fun `an alarm clock refused at the alarm cap is a platform error with no fallback and no leftover slot`() = runTest {
        val scheduler: AlarmScheduler = scheduler()
        scheduler.schedule(alarm(AlarmDelivery.Standard, fireAt = 5_000L))

        // More attempts than the id has slots: a slot left behind would change the message.
        repeat(AlarmIntents.SLOT_COUNT + 1) {
            assertEquals(
                AlarmScheduleResult.Failed(AlarmFailure.PlatformError(LIMIT_MESSAGE)),
                scheduler.schedule(alarm(orStandard, fireAt = 20_000L)),
            )
        }

        assertEquals(listOf(5_000L), armed().map { it.triggerAtTime })
        assertEquals(alarm(AlarmDelivery.Standard, fireAt = 5_000L), delivered())
    }

    @Test
    fun `replacing a standard alarm with an alarm clock and back leaves one alarm`() = runTest {
        val scheduler: AlarmScheduler = scheduler()
        scheduler.schedule(alarm(AlarmDelivery.Standard, fireAt = 5_000L))

        scheduler.schedule(alarm(orStandard, fireAt = 20_000L))

        assertEquals(listOf(20_000L), armed().map { it.triggerAtTime })
        assertEquals(20_000L, alarmManager.nextAlarmClock?.triggerTime)

        scheduler.schedule(alarm(AlarmDelivery.Standard, fireAt = 30_000L))

        assertEquals(listOf(30_000L), armed().map { it.triggerAtTime })
        assertNull(alarmManager.nextAlarmClock)
    }

    @Test
    fun `cancel and cancelAll remove an alarm clock`() = runTest {
        val scheduler: AlarmScheduler = scheduler()
        scheduler.schedule(alarm(orStandard))
        scheduler.cancel("a")
        assertEquals(0, armed().size)

        scheduler.schedule(alarm(orStandard))
        scheduler.cancelAll(listOf("a"))
        assertEquals(0, armed().size)
    }

    @Test
    fun `a time already past is armed as an alarm clock`() = runTest {
        assertEquals(AlarmScheduleResult.AlarmClock, scheduler().schedule(alarm(orFail, fireAt = -5_000L)))
        assertEquals(listOf(-5_000L), armed().map { it.triggerAtTime })
    }

    @Test
    fun `the fallback choice survives the trip to the handler`() {
        listOf(AlarmDelivery.Standard, orStandard, orFail).forEach { delivery: AlarmDelivery ->
            val intent: Intent = AlarmIntents.toIntent(context, alarm(delivery), keys)
            assertEquals(alarm(delivery), AlarmIntents.fromIntent(intent, keys))
        }
    }

    @Test
    fun `an intent without the delivery extra or with an unknown one reads as standard`() {
        val intent: Intent = AlarmIntents.toIntent(context, alarm(orFail), keys)
        intent.removeExtra("kmptoolkit_alarm_delivery")
        assertEquals(AlarmDelivery.Standard, AlarmIntents.fromIntent(intent, keys)?.delivery)

        intent.putExtra("kmptoolkit_alarm_delivery", "a newer value")
        assertEquals(AlarmDelivery.Standard, AlarmIntents.fromIntent(intent, keys)?.delivery)
    }

    @Test
    fun `a throwing resolver propagates and leaves the earlier alarm as it was`() = runTest {
        val scheduler: AlarmScheduler = scheduler { throw IllegalStateException("resolver") }
        scheduler.schedule(alarm(AlarmDelivery.Standard, fireAt = 5_000L))

        assertFailsWith<IllegalStateException> { scheduler.schedule(alarm(orStandard, fireAt = 20_000L)) }

        assertEquals(listOf(5_000L), armed().map { it.triggerAtTime })
        assertEquals(AlarmScheduleResult.Exact, scheduler.schedule(alarm(AlarmDelivery.Standard)))
    }

    @Test
    fun `a schedule cancelled while waiting for the lock arms nothing`() = runTest {
        val scheduler: AlarmScheduler = scheduler()
        AndroidAlarmScheduler.platformCalls.lock()
        try {
            val job = launch(start = CoroutineStart.UNDISPATCHED) { scheduler.schedule(alarm(orStandard)) }
            job.cancelAndJoin()
        } finally {
            AndroidAlarmScheduler.platformCalls.unlock()
        }

        assertEquals(0, armed().size)
    }

    /** Reports the access as held and rejects the alarm-clock call, as a mid-flight revoke does. */
    @Implements(AlarmManager::class)
    class ClockRevokedShadowAlarmManager : ShadowAlarmManager() {

        @Implementation
        public override fun setAlarmClock(info: AlarmManager.AlarmClockInfo?, operation: PendingIntent?) {
            throw SecurityException("Caller needs SCHEDULE_EXACT_ALARM permission")
        }
    }

    /** Rejects the alarm-clock call the way Android 12+ does once an app holds 500 alarms. */
    @Implements(AlarmManager::class)
    class ClockLimitShadowAlarmManager : ShadowAlarmManager() {

        @Implementation
        public override fun setAlarmClock(info: AlarmManager.AlarmClockInfo?, operation: PendingIntent?) {
            throw IllegalStateException(LIMIT_MESSAGE)
        }
    }

    private companion object {
        const val LIMIT_MESSAGE: String = "Maximum limit of concurrent alarms 500 reached"
        val REFUSED: AlarmScheduleResult = AlarmScheduleResult.Failed(
            AlarmFailure.AlarmClockNotAvailable(AlarmClockUnavailable.PermissionDenied),
        )
    }
}
