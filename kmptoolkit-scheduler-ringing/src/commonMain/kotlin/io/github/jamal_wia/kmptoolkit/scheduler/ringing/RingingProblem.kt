package io.github.jamal_wia.kmptoolkit.scheduler.ringing

/** Something that keeps an alarm from ringing in full. Typed, never text to show a user. */
public enum class RingingProblem {
    /** Android: no exact-alarm access. */
    ExactAlarmAccess,

    /** Android: notifications are off for the app. */
    NotificationsOff,

    /** Android: the app may not show a full-screen intent. */
    FullScreenIntent,

    /** Android: a foreground-service permission is not declared. */
    ForegroundServicePermission,

    /** Android: `VIBRATE` is not declared. */
    VibratePermission,

    /** Android: `WAKE_LOCK` is not declared. */
    WakeLockPermission,

    /** iOS: the version has no AlarmKit. */
    UnsupportedOsVersion,

    /** iOS: `NSAlarmKitUsageDescription` is missing or empty. */
    UsageDescription,

    /** iOS: AlarmKit is not authorized. */
    AlarmAuthorization,

    /** iOS: an alarm needs a widget extension and the app has none. */
    WidgetExtension,
}
