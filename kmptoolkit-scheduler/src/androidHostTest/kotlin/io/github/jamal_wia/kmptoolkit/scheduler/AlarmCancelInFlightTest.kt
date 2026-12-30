package io.github.jamal_wia.kmptoolkit.scheduler

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBroadcastPendingResult
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

/** A broadcast AlarmManager has sent is still on its way while the app cancels its alarm. */
@OptIn(ToolkitInternalApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlarmCancelInFlightTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val fired: MutableList<String> = mutableListOf()
    private val checks: MutableList<Boolean> = mutableListOf()
    private var whileHandling: suspend () -> Unit = {}

    private val handler = object : AlarmHandler {
        override val type: String = "T"
        override suspend fun onFire(alarm: ScheduledAlarm) {
            val cancelled: () -> Boolean = alarmCancellationCheck()
            checks += cancelled()
            whileHandling()
            checks += cancelled()
            fired += alarm.id
        }
    }

    @Before
    fun clean() {
        AlarmDispatch.reset()
    }

    @After
    fun reset() {
        AlarmDispatch.reset()
    }

    private fun alarm(): ScheduledAlarm = ScheduledAlarm(
        id = "a",
        type = "T",
        fireAtEpochMillis = 1L,
        notification = AlarmNotification("t", "b", "c"),
    )

    private fun armed(): Intent {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        return Intent(shadowOf(shadowOf(manager).scheduledAlarms.single().operation!!).savedIntent)
    }

    /** Delivers [intent] as the framework does and returns once the receiver has finished. */
    private fun deliver(intent: Intent) {
        val receiver = AlarmReceiver()
        val create = ShadowBroadcastPendingResult::class.java.getDeclaredMethod(
            "create", Int::class.javaPrimitiveType, String::class.java, Bundle::class.java, Boolean::class.javaPrimitiveType,
        )
        create.isAccessible = true
        val result = create.invoke(null, 0, null, null, false) as BroadcastReceiver.PendingResult
        BroadcastReceiver::class.java.getMethod("setPendingResult", BroadcastReceiver.PendingResult::class.java)
            .invoke(receiver, result)
        receiver.onReceive(context, intent)
        val shadow: Any = Shadow.extract(result)
        (shadow.javaClass.getMethod("getFuture").invoke(shadow) as Future<*>).get(30, TimeUnit.SECONDS)
    }

    @Test
    fun `an alarm cancelled while its broadcast is on the way is not delivered`() = runBlocking<Unit> {
        val scheduler: AlarmScheduler = createAlarmScheduler(context, handlers = listOf(handler))
        scheduler.schedule(alarm())
        val inFlight: Intent = armed()

        scheduler.cancel("a")
        deliver(inFlight)

        assertEquals(emptyList(), fired)
    }

    @Test
    fun `an alarm armed again after the cancel is delivered and the earlier broadcast is not`() = runBlocking<Unit> {
        val scheduler: AlarmScheduler = createAlarmScheduler(context, handlers = listOf(handler))
        scheduler.schedule(alarm())
        val inFlight: Intent = armed()
        scheduler.cancel("a")
        scheduler.schedule(alarm())

        deliver(inFlight)
        assertEquals(emptyList(), fired)
        deliver(armed())

        assertEquals(listOf("a"), fired)
    }

    @Test
    fun `a handler learns of a cancel that lands while it runs`() = runBlocking<Unit> {
        val scheduler: AlarmScheduler = createAlarmScheduler(context, handlers = listOf(handler))
        scheduler.schedule(alarm())
        whileHandling = { scheduler.cancel("a") }

        deliver(armed())

        assertEquals(listOf(false, true), checks)
    }
}
