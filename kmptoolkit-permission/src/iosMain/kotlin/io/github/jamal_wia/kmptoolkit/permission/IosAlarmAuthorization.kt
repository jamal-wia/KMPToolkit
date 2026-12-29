package io.github.jamal_wia.kmptoolkit.permission

/**
 * The AlarmKit authorization behind [IosPermission.Alarms], supplied by the app through
 * [IosPermissionOptions.alarmAuthorization].
 *
 * AlarmKit has a Swift API only, so this module does not call it and links neither it nor any Swift code.
 * Implement the two functions over `AlarmManager.shared`, or over whatever already wraps it in your app.
 * The controller calls them only on iOS 26 and later, with `NSAlarmKitUsageDescription` in `Info.plist`.
 *
 * An exception from either function is logged and does not reach the caller of the controller, a
 * `CancellationException` of the implementation's own (a timeout inside it) included. A cancellation of
 * the caller is passed on.
 */
public interface IosAlarmAuthorization {

    /** The current authorization, `AlarmManager.authorizationState`. Must not show any UI. */
    public suspend fun status(): IosAlarmAuthorizationStatus

    /**
     * Asks the user, `AlarmManager.requestAuthorization()`, and returns once they have answered. Called only
     * while [status] is [IosAlarmAuthorizationStatus.NotDetermined].
     */
    public suspend fun request(): IosAlarmAuthorizationStatus
}

/** AlarmKit's `AlarmManager.AuthorizationState`. */
public enum class IosAlarmAuthorizationStatus {

    /** The user has not been asked. Reads [PermissionStatus.NotDetermined]. */
    NotDetermined,

    /** The user refused. iOS does not ask again: reads [PermissionStatus.PermanentlyDenied]. */
    Denied,

    /** The app may schedule alarms. Reads [PermissionStatus.Granted]. */
    Authorized,
}

/** The [PermissionStatus] of an AlarmKit authorization. */
internal fun alarmStatus(status: IosAlarmAuthorizationStatus): PermissionStatus = when (status) {
    IosAlarmAuthorizationStatus.NotDetermined -> PermissionStatus.NotDetermined
    IosAlarmAuthorizationStatus.Denied -> PermissionStatus.PermanentlyDenied
    IosAlarmAuthorizationStatus.Authorized -> PermissionStatus.Granted
}
