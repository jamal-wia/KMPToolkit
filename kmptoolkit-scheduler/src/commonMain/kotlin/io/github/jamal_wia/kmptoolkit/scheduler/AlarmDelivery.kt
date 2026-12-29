package io.github.jamal_wia.kmptoolkit.scheduler

/**
 * How one alarm is to be delivered.
 *
 * The choice is per alarm, because one app has both reminders and alarms. It holds no platform
 * objects: Android rebuilds the alarm from intent extras when it fires, so the delivery, its
 * fallback included, comes back with the [ScheduledAlarm] the handler receives.
 */
public sealed interface AlarmDelivery {

    /** An exact-time alarm: `setExactAndAllowWhileIdle` on Android, a local notification on iOS. */
    public data object Standard : AlarmDelivery

    /**
     * An alarm the system treats as an alarm clock.
     *
     * On Android it is armed with `AlarmManager.setAlarmClock`, which the system does not move and
     * leaves low-power modes to deliver, and which the user may see as their "next alarm". On iOS it
     * is handed to the `AlarmClockEngine` passed to `createAlarmScheduler`; without one it is
     * [AlarmClockUnavailable.NotConfigured].
     *
     * It does not ring by itself on Android: the [AlarmHandler] runs as for any other alarm and shows
     * the ringing UI. Ringing until stopped, with snooze, is what the separate
     * `kmptoolkit-scheduler-ringing` module is for. It is not a promise against a vendor's power
     * manager either.
     *
     * @param whenUnavailable what to do when an alarm clock cannot be armed.
     */
    public data class AlarmClock(
        val whenUnavailable: AlarmClockFallback = AlarmClockFallback.Standard,
    ) : AlarmDelivery
}

/** What [AlarmScheduler.schedule] does with an [AlarmDelivery.AlarmClock] that cannot be armed. */
public enum class AlarmClockFallback {

    /**
     * Arm a [AlarmDelivery.Standard] alarm instead and answer [AlarmScheduleResult.FellBack].
     *
     * On Android only missing exact-alarm access leads here. Any other refusal of `AlarmManager`
     * (its cap of 500 alarms, a restarting system server) would refuse the standard alarm too, and is
     * [AlarmScheduleResult.Failed] with [AlarmFailure.PlatformError].
     */
    Standard,

    /** Arm nothing and answer [AlarmScheduleResult.Failed] with [AlarmFailure.AlarmClockNotAvailable]. */
    Fail,
}

/** Why an alarm clock could not be armed. Typed, never text to show a user. */
public sealed interface AlarmClockUnavailable {

    /** The OS version has no alarm-clock mechanism the library or the engine can use. */
    public data object UnsupportedOsVersion : AlarmClockUnavailable

    /**
     * iOS: no `AlarmClockEngine` was passed, or the app lacks something the engine needs, such as an
     * `Info.plist` key or a widget extension.
     */
    public data object NotConfigured : AlarmClockUnavailable

    /** The permission has not been asked for yet; `schedule` never shows the prompt itself. */
    public data object PermissionNotRequested : AlarmClockUnavailable

    /** The permission is denied; on Android the app holds no exact-alarm access. */
    public data object PermissionDenied : AlarmClockUnavailable

    /** The system accepts no further alarm clocks from this app. */
    public data object LimitReached : AlarmClockUnavailable

    /**
     * The platform refused for another reason.
     *
     * @param message a diagnostic for logs; not localized and not a stable value to match on.
     */
    public data class PlatformError(val message: String?) : AlarmClockUnavailable
}
