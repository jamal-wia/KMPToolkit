package io.github.jamal_wia.kmptoolkit.permission

/**
 * Why a [PermissionRequestFlow] stopped for the app's own explanation.
 *
 * **This set can grow in a minor release**: give an exhaustive `when` over it an `else` branch.
 */
public sealed interface ExplanationMoment {

    /** The permission was never asked for and the system dialog would come next. */
    public data object BeforeFirstRequest : ExplanationMoment

    /** The user refused once and can still be asked again. */
    public data object AfterRefusal : ExplanationMoment

    /** A request would show nothing: only the app's settings page can change the grant. */
    public data object SettingsOnly : ExplanationMoment

    /**
     * The user was sent to a system screen for [trip] and came back without what was missing.
     */
    public data class StillMissingAfterSettings(public val trip: ExplanationMoment) : ExplanationMoment

    /** The permission is granted on a system screen, so asking leaves the app. */
    public data object BeforeSettingsScreen : ExplanationMoment

    /** The grant is narrower than asked for ([PermissionStatus.Limited]). */
    public data object PartialGrant : ExplanationMoment

    /** Something other than the user's own choice withholds the permission. */
    public data object Restricted : ExplanationMoment

    /** The device-wide [service] is switched off. */
    public data class ServiceDisabled(public val service: DeviceService) : ExplanationMoment

    /** The device has no hardware for the capability. */
    public data object HardwareAbsent : ExplanationMoment
}

/**
 * What [PermissionRequestFlow.explanationAccepted] will do from the current moment, so the app can
 * label its button.
 */
public enum class ExplanationNext {
    /** Shows a system dialog. */
    SystemDialog,

    /** Opens the system screen that grants the permission; the request returns when the user is back. */
    SystemScreen,

    /** Opens the app's settings page. */
    AppSettings,

    /** Opens the screen that turns the missing [DeviceService] on. */
    ServiceSettings,

    /** Nothing more can be done: the explanation is informational and accepting ends the flow. */
    Nothing,
}

/** Whether the flow stops for an explanation before asking again after a refusal. */
public enum class AfterRefusalExplanation {
    /** Every time. */
    Always,

    /** Only when the platform advises it ([PermissionStatus.Denied.explainFirst]). */
    WhenAdvised,

    /** Never: ask straight away. */
    Never,
}

/** What the flow does about hardware that is absent or a device service that is off. */
public enum class AvailabilityHandling {
    /** Stops for the app's explanation. */
    Explain,

    /** Ends at [PermissionFlowState.NotGranted] without asking. */
    End,

    /** Does not check: the flow goes on as if the capability were available. */
    Ignore,
}

/**
 * Which moments stop a [PermissionRequestFlow] for the app's own explanation.
 *
 * An app-wide default is a `val` of the app's; a per-permission or per-call-site override is `copy()`.
 *
 * @param beforeFirstRequest stop before the first system dialog.
 * @param afterRefusal whether to stop before asking again after a refusal.
 * @param settingsOnly stop when only the app's settings page can change the grant; otherwise the flow
 *   ends at [NotGrantedReason.PermanentlyDenied].
 * @param stillMissingAfterSettings stop when the user comes back from a system screen without what was
 *   missing; otherwise the flow ends at [NotGrantedReason.StillMissingAfterSettings].
 * @param beforeSettingsScreen stop before a request that leaves the app for a system screen.
 * @param partialGrant stop on a [PermissionStatus.Limited] grant to offer widening it.
 * @param restricted stop to say the permission is restricted; otherwise the flow ends at
 *   [NotGrantedReason.Restricted].
 * @param serviceDisabled what to do when a needed [DeviceService] is off.
 * @param hardwareAbsent what to do when the device lacks the hardware.
 */
public class ExplanationPolicy(
    public val beforeFirstRequest: Boolean = false,
    public val afterRefusal: AfterRefusalExplanation = AfterRefusalExplanation.WhenAdvised,
    public val settingsOnly: Boolean = true,
    public val stillMissingAfterSettings: Boolean = false,
    public val beforeSettingsScreen: Boolean = true,
    public val partialGrant: Boolean = false,
    public val restricted: Boolean = false,
    public val serviceDisabled: AvailabilityHandling = AvailabilityHandling.Ignore,
    public val hardwareAbsent: AvailabilityHandling = AvailabilityHandling.End,
) {
    // Not a data class, so that a new moment stays an additive change. When adding a property, keep the
    // previous constructor and copy() as @Deprecated(level = HIDDEN) overloads for binary compatibility.

    /** This policy with the given switches replaced. */
    public fun copy(
        beforeFirstRequest: Boolean = this.beforeFirstRequest,
        afterRefusal: AfterRefusalExplanation = this.afterRefusal,
        settingsOnly: Boolean = this.settingsOnly,
        stillMissingAfterSettings: Boolean = this.stillMissingAfterSettings,
        beforeSettingsScreen: Boolean = this.beforeSettingsScreen,
        partialGrant: Boolean = this.partialGrant,
        restricted: Boolean = this.restricted,
        serviceDisabled: AvailabilityHandling = this.serviceDisabled,
        hardwareAbsent: AvailabilityHandling = this.hardwareAbsent,
    ): ExplanationPolicy = ExplanationPolicy(
        beforeFirstRequest = beforeFirstRequest,
        afterRefusal = afterRefusal,
        settingsOnly = settingsOnly,
        stillMissingAfterSettings = stillMissingAfterSettings,
        beforeSettingsScreen = beforeSettingsScreen,
        partialGrant = partialGrant,
        restricted = restricted,
        serviceDisabled = serviceDisabled,
        hardwareAbsent = hardwareAbsent,
    )

    private fun values(): List<Any> = listOf(
        beforeFirstRequest,
        afterRefusal,
        settingsOnly,
        stillMissingAfterSettings,
        beforeSettingsScreen,
        partialGrant,
        restricted,
        serviceDisabled,
        hardwareAbsent,
    )

    override fun equals(other: Any?): Boolean = other is ExplanationPolicy && other.values() == values()

    override fun hashCode(): Int = values().hashCode()

    override fun toString(): String =
        "ExplanationPolicy(beforeFirstRequest=$beforeFirstRequest, afterRefusal=$afterRefusal, " +
            "settingsOnly=$settingsOnly, stillMissingAfterSettings=$stillMissingAfterSettings, " +
            "beforeSettingsScreen=$beforeSettingsScreen, partialGrant=$partialGrant, restricted=$restricted, " +
            "serviceDisabled=$serviceDisabled, hardwareAbsent=$hardwareAbsent)"
}

/**
 * Why a [PermissionRequestFlow] ended without a usable grant.
 *
 * **This set can grow in a minor release**: give an exhaustive `when` over it an `else` branch.
 */
public sealed interface NotGrantedReason {

    /** The system dialog or screen was answered "no". */
    public data object RefusedInSystemUi : NotGrantedReason

    /** The user declined the app's explanation shown for [at]. */
    public data class Declined(public val at: ExplanationMoment) : NotGrantedReason

    /** Only the settings page could change the grant and the policy does not explain that. */
    public data object PermanentlyDenied : NotGrantedReason

    /** The user came back from the system screen for [trip] without what was missing. */
    public data class StillMissingAfterSettings(public val trip: ExplanationMoment) : NotGrantedReason

    /** The grant is [PermissionStatus.Limited] and the flow requires full access. */
    public data object PartialOnly : NotGrantedReason

    /** The permission is withheld by something other than the user's own choice. */
    public data object Restricted : NotGrantedReason

    /** The device has no hardware for the capability. */
    public data object HardwareAbsent : NotGrantedReason

    /** The device-wide [service] is off. */
    public data class ServiceDisabled(public val service: DeviceService) : NotGrantedReason

    /** The permission does not exist here ([PermissionStatus.Unavailable]). */
    public data object Unavailable : NotGrantedReason

    /** The system screen could not be opened. */
    public data object SettingsUnavailable : NotGrantedReason
}
