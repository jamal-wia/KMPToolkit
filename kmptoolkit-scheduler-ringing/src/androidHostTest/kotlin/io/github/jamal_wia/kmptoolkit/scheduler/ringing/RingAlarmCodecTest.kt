package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.content.Intent
import android.os.Parcel
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmClockFallback
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmDelivery
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class RingAlarmCodecTest {

    /** Through a parcel, as the system hands a service intent back. */
    private fun redelivered(intent: Intent): Intent {
        val parcel: Parcel = Parcel.obtain()
        return try {
            intent.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            Intent.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun everyDeliveryAndFieldSurvivesTheRoundTrip() {
        listOf(
            AlarmDelivery.Standard,
            AlarmDelivery.AlarmClock(AlarmClockFallback.Standard),
            AlarmDelivery.AlarmClock(AlarmClockFallback.Fail),
        ).forEach { delivery ->
            val original: ScheduledAlarm = SnoozeIds().snoozeOf(alarm("ü/?#"), 42L).copy(delivery = delivery)

            assertEquals(original, RingAlarmCodec.read(redelivered(RingAlarmCodec.write(Intent(), original))))
        }
    }

    @Test
    fun anEmptyPayloadStaysEmpty() {
        val original: ScheduledAlarm = alarm("a", payload = emptyMap())

        assertEquals(original, RingAlarmCodec.read(redelivered(RingAlarmCodec.write(Intent(), original))))
    }

    @Test
    fun anIntentWithoutAnAlarmReadsAsNone() {
        assertNull(RingAlarmCodec.read(Intent()))
        assertNull(RingAlarmCodec.read(Intent().putExtra("kmptoolkit_ringing_id", "a")))
    }
}
