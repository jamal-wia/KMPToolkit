package io.github.jamal_wia.kmptoolkit.scheduler

import android.os.SystemClock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.updateAndGet

/**
 * Which alarms were cancelled, so that a broadcast AlarmManager had already sent is not delivered.
 * Each arming and each cancel takes a [stamp]: a delivery armed before the last cancel of its id is
 * over. An alarm is known by the data URI its intent carries, which is what a cancel matches too: an alarm
 * a cancel cannot reach, armed under an earlier intent scheme, is still delivered. The stamps follow the clock of the current boot, which an armed alarm does not outlive, so they
 * hold for an alarm armed by an earlier process too.
 */
internal object AlarmCancellations {

    private val last: MutableStateFlow<Long> = MutableStateFlow(0L)
    // Changed in place: an app may cancel many ids, and a copy per cancel would cost their square.
    private val cancelled: ConcurrentHashMap<String, Long> = ConcurrentHashMap()

    /** Greater than every stamp taken before, also where the clock has not moved. */
    fun stamp(): Long = last.updateAndGet { maxOf(SystemClock.elapsedRealtimeNanos(), it + 1) }

    fun cancel(alarm: String) {
        cancelled[alarm] = stamp()
    }

    fun isCancelled(alarm: String, armedAt: Long): Boolean = cancelled[alarm]?.let { it > armedAt } == true

    /** Test seam. */
    fun reset() {
        cancelled.clear()
    }
}

/** The alarm a handler is being given, as the receiver got it. */
internal class AlarmDeliveryContext(
    val alarm: String,
    val armedAt: Long,
) : AbstractCoroutineContextElement(Key) {

    companion object Key : CoroutineContext.Key<AlarmDeliveryContext>
}

/**
 * Called from [AlarmHandler.onFire]: a check that answers whether the alarm being delivered has been
 * cancelled meanwhile. For a handler that takes its alarm into account only later, under a lock of its
 * own. Outside a delivery it answers false.
 */
@ToolkitInternalApi
public suspend fun alarmCancellationCheck(): () -> Boolean {
    val delivery: AlarmDeliveryContext = currentCoroutineContext()[AlarmDeliveryContext] ?: return { false }
    return { AlarmCancellations.isCancelled(delivery.alarm, delivery.armedAt) }
}
