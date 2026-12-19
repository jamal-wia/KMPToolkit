package io.github.jamal_wia.kmptoolkit.permission

/**
 * A device-wide switch a permission's capability needs besides the grant.
 *
 * **This set can grow in a minor release**: give an exhaustive `when` over it an `else` branch.
 */
public enum class DeviceService {
    /** Location services, device-wide. */
    Location,

    /** The Bluetooth radio switch. */
    Bluetooth,

    /** The NFC switch. Android only: iOS has none. */
    Nfc,
}

/**
 * Whether the capability behind a permission can be used on this device right now, the grant aside —
 * [PermissionController.availability].
 */
public sealed interface PermissionAvailability {

    /** Nothing besides the grant stands in the way, as far as the controller knows. */
    public data object Available : PermissionAvailability

    /** The device has no such hardware. Permanent. */
    public data object HardwareAbsent : PermissionAvailability

    /**
     * The device-wide [service] is switched off.
     *
     * @param canOpenSettings whether [PermissionController.openServiceSettings] has a screen to open
     *   to turn it on.
     * @param readsAsRefusal whether the platform reports the grant as refused (or leaves it
     *   undetermined) and cannot grant it while this service is off, as iOS does for location: a
     *   [PermissionStatus.PermanentlyDenied] read meanwhile says nothing about the user's choice. A
     *   [PermissionRequestFlow] with the grant missing then reports the service instead of asking, even
     *   under [AvailabilityHandling.Ignore], because asking shows no usable dialog and the settings for
     *   a refusal would be the wrong ones.
     */
    public data class ServiceDisabled(
        public val service: DeviceService,
        public val canOpenSettings: Boolean,
        public val readsAsRefusal: Boolean = false,
    ) : PermissionAvailability

    /**
     * The app's notification channel behind a [CommonPermission.NotificationChannel] is switched off, or
     * its channel group is. Android 8+ only.
     *
     * @param groupBlocked whether the channel's group is off (Android 9+). Reported before the channel's
     *   own switch, which does nothing while the group is off.
     */
    public data class NotificationChannelDisabled(public val groupBlocked: Boolean) : PermissionAvailability
}

/**
 * What [PermissionController.request] would put on screen from a given status.
 *
 * These three cases are all there are: the set does not grow.
 */
public enum class RequestSurface {
    /** A dialog over the app: a runtime permission dialog, a role chooser, an iOS prompt. */
    SystemDialog,

    /** A full system screen the user leaves the app for, such as a special access's Settings page. */
    SystemScreen,

    /** Nothing would show. */
    None,
}
