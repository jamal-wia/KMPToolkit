package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmDelivery
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmNotification
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

internal fun alarm(
    id: String,
    delivery: AlarmDelivery = AlarmDelivery.AlarmClock(),
    payload: Map<String, String> = mapOf("k" to "v"),
    fireAt: Long = 1_000L,
): ScheduledAlarm = ScheduledAlarm(
    id = id,
    type = "wake",
    fireAtEpochMillis = fireAt,
    notification = AlarmNotification("title", "body", "channel"),
    payload = payload,
    delivery = delivery,
)

internal fun presentation(snooze: Duration? = 5.minutes): RingPresentation = RingPresentation(
    title = "title",
    stopLabel = "stop",
    snooze = snooze?.let { RingSnooze("snooze", it) },
)
