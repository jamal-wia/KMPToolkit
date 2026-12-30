package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmDelivery
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm

/**
 * The id of a snooze and the way back from it.
 *
 * A snooze is armed under an id of its own, because the app may arm the next occurrence under the
 * alarm's id while this one rings. It carries the alarm's id in its payload rather than having it cut
 * out of the snooze id, so the way back never mistakes an app's own id for a snooze.
 *
 * The way there is not as safe: `<another alarm's id> + suffix` is reserved. An app alarm with such an
 * id is replaced by that other alarm's snooze and removed by its cancel. The suffix must also stay the
 * same across app versions, or a snooze armed under the old one can no longer be cancelled.
 */
internal class SnoozeIds(private val suffix: String = DEFAULT_SUFFIX) {

    init {
        require(suffix.isNotEmpty()) { "The snooze id suffix must not be empty." }
    }

    /** The id a snooze of the alarm [id] is armed under. */
    fun snoozeId(id: String): String = id + suffix

    /** The snooze of [alarm], which carries the app's own id, to ring at [fireAtEpochMillis]. */
    fun snoozeOf(alarm: ScheduledAlarm, fireAtEpochMillis: Long): ScheduledAlarm = alarm.copy(
        id = snoozeId(alarm.id),
        fireAtEpochMillis = fireAtEpochMillis,
        payload = alarm.payload + (PAYLOAD_SNOOZE_OF to alarm.id),
        delivery = alarm.delivery as? AlarmDelivery.AlarmClock ?: AlarmDelivery.AlarmClock(),
    )

    /** [fired] as the app knows it: a snooze gets the alarm's id back and loses the marker. */
    fun originalOf(fired: ScheduledAlarm): ScheduledAlarm {
        val original: String = fired.payload[PAYLOAD_SNOOZE_OF]?.takeIf { it.isNotBlank() } ?: return fired
        return fired.copy(id = original, payload = fired.payload - PAYLOAD_SNOOZE_OF)
    }

    companion object {
        const val DEFAULT_SUFFIX: String = "#snooze"

        /** Reserved payload key. A wire format: an armed snooze outlives the app version that wrote it. */
        const val PAYLOAD_SNOOZE_OF: String = "kmptoolkit_ringing_snooze_of"
    }
}
