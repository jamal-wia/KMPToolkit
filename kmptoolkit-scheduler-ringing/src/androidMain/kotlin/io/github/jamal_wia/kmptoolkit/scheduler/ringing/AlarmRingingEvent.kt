package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduleResult
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm

/** One alarm that rings now; [alarm] carries the app's own id, also for a snoozed ring. */
public data class RingingAlarm(
    val alarm: ScheduledAlarm,
    val presentation: RingPresentation,
) {
    /** The alarm's id. */
    val id: String get() = alarm.id
}

/**
 * Told what happens to ringing alarms, one event at a time and in order, on a background thread.
 *
 * It should return quickly: later events wait, and when an alarm fires the system's time limit for the
 * broadcast runs while it does. What it throws is logged and dropped. Delivery is best effort: a
 * process the system kills takes its undelivered events with it.
 */
public fun interface AlarmRingingListener {
    public suspend fun onEvent(event: AlarmRingingEvent)
}

/** What happened to the alarm [id]. */
public sealed interface AlarmRingingEvent {

    /** The app's own id of the alarm. */
    public val id: String

    /** The alarm began to ring. Told again when a ring is resumed after the process was killed. */
    public data class Started(val ringing: RingingAlarm) : AlarmRingingEvent {
        override val id: String get() = ringing.id
    }

    /** The ringing ended without a snooze. */
    public data class Stopped(override val id: String, val by: AlarmStopReason) : AlarmRingingEvent

    /**
     * A snooze was armed and the ringing ended.
     *
     * @param snooze the alarm as it was armed. A reboot drops it: scheduling this again restores it.
     * @param untilEpochMillis when it rings again.
     * @param result what the scheduler granted.
     */
    public data class Snoozed(
        override val id: String,
        val snooze: ScheduledAlarm,
        val untilEpochMillis: Long,
        val result: AlarmScheduleResult.Armed,
    ) : AlarmRingingEvent

    /**
     * A snooze could not be armed, so the alarm keeps ringing. A limit that snoozes tries again, and is
     * told again, after each period.
     */
    public data class SnoozeRefused(
        override val id: String,
        val result: AlarmScheduleResult.Failed,
    ) : AlarmRingingEvent

    /**
     * The alarm does not ring in full.
     *
     * @param problems what the device or the app's setup lacks for this alarm. Empty when the system
     *   refused the service without a reason the library can read.
     * @param onlyNotification true when the service could not run and the fallback notification is all
     *   there is. With [RingingProblem.NotificationsOff] as well, nothing can be shown or played.
     */
    public data class Degraded(
        override val id: String,
        val problems: Set<RingingProblem>,
        val onlyNotification: Boolean,
    ) : AlarmRingingEvent
}

/** Who ended a ringing alarm. */
public enum class AlarmStopReason {
    /** A call to [AlarmRinging.stop]. */
    Request,

    /** A call to [AlarmRinging.cancel]. */
    Cancel,

    /** The stop button of the notification or of the built-in screen. */
    Button,

    /** A [RingLimit], or the one-minute limit of a ring that has no visible control. */
    Limit,

    /**
     * The service may not run and notifications are off, so there was nothing to show or play. A
     * [AlarmRingingEvent.Degraded] with the reasons comes with it.
     */
    NothingToShow,
}
