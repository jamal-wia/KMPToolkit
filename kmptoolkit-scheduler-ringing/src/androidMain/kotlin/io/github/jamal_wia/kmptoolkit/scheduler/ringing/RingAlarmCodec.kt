package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.content.Intent
import android.os.Bundle
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmClockFallback
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmDelivery
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmNotification
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm

/**
 * Carries a fired [ScheduledAlarm] in the extras of the ring service's intent, so that nothing
 * depends on memory and a redelivered intent brings the same ring back.
 */
internal object RingAlarmCodec {

    private const val ID = "kmptoolkit_ringing_id"
    private const val TYPE = "kmptoolkit_ringing_type"
    private const val FIRE_AT = "kmptoolkit_ringing_fire_at"
    private const val TITLE = "kmptoolkit_ringing_title"
    private const val BODY = "kmptoolkit_ringing_body"
    private const val CHANNEL = "kmptoolkit_ringing_channel"
    private const val PAYLOAD = "kmptoolkit_ringing_payload"
    private const val DELIVERY = "kmptoolkit_ringing_delivery"

    private const val DELIVERY_STANDARD = "standard"
    private const val DELIVERY_CLOCK_OR_STANDARD = "alarm_clock:standard"
    private const val DELIVERY_CLOCK_OR_FAIL = "alarm_clock:fail"

    fun write(intent: Intent, alarm: ScheduledAlarm): Intent = intent.apply {
        putExtra(ID, alarm.id)
        putExtra(TYPE, alarm.type)
        putExtra(FIRE_AT, alarm.fireAtEpochMillis)
        putExtra(TITLE, alarm.notification.title)
        putExtra(BODY, alarm.notification.body)
        putExtra(CHANNEL, alarm.notification.channelId)
        putExtra(PAYLOAD, Bundle().also { bundle -> alarm.payload.forEach { (k, v) -> bundle.putString(k, v) } })
        putExtra(
            DELIVERY,
            when (val delivery: AlarmDelivery = alarm.delivery) {
                AlarmDelivery.Standard -> DELIVERY_STANDARD
                is AlarmDelivery.AlarmClock -> when (delivery.whenUnavailable) {
                    AlarmClockFallback.Standard -> DELIVERY_CLOCK_OR_STANDARD
                    AlarmClockFallback.Fail -> DELIVERY_CLOCK_OR_FAIL
                }
            },
        )
    }

    /** The alarm [write] put there, or null if [intent] carries none. */
    fun read(intent: Intent): ScheduledAlarm? {
        val id: String = intent.getStringExtra(ID)?.takeIf { it.isNotBlank() } ?: return null
        val type: String = intent.getStringExtra(TYPE)?.takeIf { it.isNotBlank() } ?: return null
        val payload: Bundle? = intent.getBundleExtra(PAYLOAD)
        return ScheduledAlarm(
            id = id,
            type = type,
            fireAtEpochMillis = intent.getLongExtra(FIRE_AT, 0L),
            notification = AlarmNotification(
                title = intent.getStringExtra(TITLE).orEmpty(),
                body = intent.getStringExtra(BODY).orEmpty(),
                channelId = intent.getStringExtra(CHANNEL).orEmpty(),
            ),
            payload = payload?.keySet()?.mapNotNull { key -> payload.getString(key)?.let { key to it } }
                ?.toMap().orEmpty(),
            delivery = when (intent.getStringExtra(DELIVERY)) {
                DELIVERY_CLOCK_OR_STANDARD -> AlarmDelivery.AlarmClock(AlarmClockFallback.Standard)
                DELIVERY_CLOCK_OR_FAIL -> AlarmDelivery.AlarmClock(AlarmClockFallback.Fail)
                else -> AlarmDelivery.Standard
            },
        )
    }
}
