package io.github.jamal_wia.kmptoolkit.scheduler.ringing

/**
 * Something that keeps an alarm from ringing in full. Typed, never text to show a user.
 *
 * The values describe the device and the app's setup, not one alarm: an app whose alarms do not use
 * what a value is about can ignore it.
 */
public enum class RingingProblem {
    /** Android: no exact-alarm access. */
    ExactAlarmAccess,

    /** Android: notifications are off for the app. */
    NotificationsOff,

    /** Android: the app may not show a full-screen intent. Matters to alarms that take the whole screen. */
    FullScreenIntent,

    /** Android: a foreground-service permission is not declared. */
    ForegroundServicePermission,

    /** Android: `VIBRATE` is not declared. Matters to alarms that vibrate. */
    VibratePermission,

    /** Android: `WAKE_LOCK` is not declared. */
    WakeLockPermission,

    /** iOS: the version has no AlarmKit. */
    UnsupportedOsVersion,

    /** iOS: `NSAlarmKitUsageDescription` is missing or empty. */
    UsageDescription,

    /** iOS: AlarmKit is not authorized. */
    AlarmAuthorization,

    /** iOS: the app has no widget extension. Only alarms with a snooze or a countdown need one. */
    WidgetExtension,
}
