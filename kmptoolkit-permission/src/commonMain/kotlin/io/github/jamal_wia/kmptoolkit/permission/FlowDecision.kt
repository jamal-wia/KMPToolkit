package io.github.jamal_wia.kmptoolkit.permission

// The pure half of PermissionRequestFlow: what stands in the way (classify), and what the policy makes
// of it (decide). Nothing here suspends or reads the platform.

/** The one thing standing between the app and the capability, before any policy is applied. */
internal sealed interface Obstacle {
    data object Unavailable : Obstacle
    data object Hardware : Obstacle
    data object Restricted : Obstacle
    data class Service(val service: DeviceService, val canOpenSettings: Boolean) : Obstacle
    data class Channel(val groupBlocked: Boolean) : Obstacle

    /** No obstacle: granted in full. */
    data object Usable : Obstacle

    /** Usable but limited; [surface] is what a request from Limited would show. */
    data class Partial(val surface: RequestSurface) : Obstacle
    data object SettingsOnly : Obstacle
    data object SettingsScreen : Obstacle
    data object FirstRequest : Obstacle
    data class Refused(val advised: Boolean) : Obstacle
}

internal sealed interface Decision {
    data class Show(val state: PermissionFlowState) : Decision
    data class Prompt(val surface: RequestSurface) : Decision
}

/**
 * The order matters: a permission that does not exist, then hardware, then a restriction, then a
 * switched-off service (only when asking cannot come first: the grant is usable or permanently
 * denied, or the platform cannot grant while the service is off), then a switched-off notification
 * channel (only on a usable grant), then the grant itself.
 * [AvailabilityHandling.Ignore] skips the hardware row, and the service row unless the switched-off
 * service is what keeps the grant missing ([PermissionAvailability.ServiceDisabled.readsAsRefusal]). The
 * channel row has its own policy field.
 */
internal fun classify(
    status: PermissionStatus,
    availability: PermissionAvailability,
    surface: RequestSurface,
    policy: ExplanationPolicy,
): Obstacle = when {
    status is PermissionStatus.Unavailable -> Obstacle.Unavailable
    availability is PermissionAvailability.HardwareAbsent && policy.hardwareAbsent != AvailabilityHandling.Ignore ->
        Obstacle.Hardware
    status is PermissionStatus.Restricted -> Obstacle.Restricted
    availability is PermissionAvailability.ServiceDisabled && serviceStands(status, availability, policy) ->
        Obstacle.Service(availability.service, availability.canOpenSettings)

    availability is PermissionAvailability.NotificationChannelDisabled && status.isUsable &&
        policy.notificationChannelDisabled != AvailabilityHandling.Ignore ->
        Obstacle.Channel(availability.groupBlocked)

    status is PermissionStatus.Granted -> Obstacle.Usable
    status is PermissionStatus.Limited -> Obstacle.Partial(surface)
    status is PermissionStatus.PermanentlyDenied || surface == RequestSurface.None -> Obstacle.SettingsOnly
    surface == RequestSurface.SystemScreen -> Obstacle.SettingsScreen
    status is PermissionStatus.Denied -> Obstacle.Refused(advised = status.explainFirst)
    else -> Obstacle.FirstRequest
}

private fun serviceStands(
    status: PermissionStatus,
    off: PermissionAvailability.ServiceDisabled,
    policy: ExplanationPolicy,
): Boolean {
    val looked: Boolean = policy.serviceDisabled != AvailabilityHandling.Ignore
    return when {
        status.isUsable -> looked
        // The platform cannot grant while this service is off, so asking would not help.
        off.readsAsRefusal -> true
        else -> looked && status is PermissionStatus.PermanentlyDenied
    }
}

/** The moment that would explain this obstacle, whatever the policy says about stopping there. */
internal val Obstacle.moment: ExplanationMoment?
    get() = when (this) {
        Obstacle.Unavailable, Obstacle.Usable -> null
        Obstacle.Hardware -> ExplanationMoment.HardwareAbsent
        Obstacle.Restricted -> ExplanationMoment.Restricted
        is Obstacle.Service -> ExplanationMoment.ServiceDisabled(service)
        is Obstacle.Channel -> ExplanationMoment.NotificationChannelDisabled(groupBlocked)
        is Obstacle.Partial -> ExplanationMoment.PartialGrant
        Obstacle.SettingsOnly -> ExplanationMoment.SettingsOnly
        Obstacle.SettingsScreen -> ExplanationMoment.BeforeSettingsScreen
        Obstacle.FirstRequest -> ExplanationMoment.BeforeFirstRequest
        is Obstacle.Refused -> ExplanationMoment.AfterRefusal
    }

/** What accepting an explanation of this obstacle does. */
internal val Obstacle.next: ExplanationNext
    get() = when (this) {
        Obstacle.Unavailable, Obstacle.Usable, Obstacle.Hardware, Obstacle.Restricted -> ExplanationNext.None
        is Obstacle.Service -> if (canOpenSettings) ExplanationNext.ServiceSettings else ExplanationNext.None
        is Obstacle.Partial ->
            if (surface == RequestSurface.SystemDialog) ExplanationNext.SystemDialog else ExplanationNext.AppSettings
        Obstacle.SettingsOnly, is Obstacle.Channel -> ExplanationNext.AppSettings
        Obstacle.SettingsScreen -> ExplanationNext.SystemScreen
        Obstacle.FirstRequest, is Obstacle.Refused -> ExplanationNext.SystemDialog
    }

internal fun decide(obstacle: Obstacle, policy: ExplanationPolicy, requiresFullAccess: Boolean): Decision {
    fun explain(): Decision = Decision.Show(
        PermissionFlowState.AwaitingExplanation(checkNotNull(obstacle.moment), obstacle.next),
    )

    fun end(reason: NotGrantedReason): Decision = Decision.Show(PermissionFlowState.NotGranted(reason))

    return when (obstacle) {
        Obstacle.Unavailable -> end(NotGrantedReason.Unavailable)
        Obstacle.Hardware ->
            if (policy.hardwareAbsent == AvailabilityHandling.Explain) explain() else end(NotGrantedReason.HardwareAbsent)
        Obstacle.Restricted -> if (policy.restricted) explain() else end(NotGrantedReason.Restricted)
        is Obstacle.Service -> {
            // Under Ignore this obstacle only exists in place of a refusal, so it stops where that would.
            val stop: Boolean = when (policy.serviceDisabled) {
                AvailabilityHandling.Explain -> true
                AvailabilityHandling.End -> false
                AvailabilityHandling.Ignore -> policy.settingsOnly
            }
            if (stop) explain() else end(NotGrantedReason.ServiceDisabled(obstacle.service))
        }
        is Obstacle.Channel ->
            if (policy.notificationChannelDisabled == AvailabilityHandling.Explain) {
                explain()
            } else {
                end(NotGrantedReason.NotificationChannelDisabled(obstacle.groupBlocked))
            }
        Obstacle.Usable -> Decision.Show(PermissionFlowState.Granted)
        is Obstacle.Partial -> if (policy.partialGrant) explain() else Decision.Show(partialOutcome(requiresFullAccess))
        Obstacle.SettingsOnly -> if (policy.settingsOnly) explain() else end(NotGrantedReason.PermanentlyDenied)
        Obstacle.SettingsScreen ->
            if (policy.beforeSettingsScreen) explain() else Decision.Prompt(RequestSurface.SystemScreen)
        Obstacle.FirstRequest ->
            if (policy.beforeFirstRequest) explain() else Decision.Prompt(RequestSurface.SystemDialog)
        is Obstacle.Refused -> {
            val stop: Boolean = when (policy.afterRefusal) {
                AfterRefusalExplanation.Always -> true
                AfterRefusalExplanation.WhenAdvised -> obstacle.advised
                AfterRefusalExplanation.Never -> false
            }
            if (stop) explain() else Decision.Prompt(RequestSurface.SystemDialog)
        }
    }
}

/** Where a limited grant comes to rest. */
internal fun partialOutcome(requiresFullAccess: Boolean): PermissionFlowState =
    if (requiresFullAccess) {
        PermissionFlowState.NotGranted(NotGrantedReason.PartialOnly)
    } else {
        PermissionFlowState.Limited
    }

/** The moment a "still missing" moment is about; any other moment is itself. */
internal val ExplanationMoment.underlying: ExplanationMoment
    get() = if (this is ExplanationMoment.StillMissingAfterSettings) trip.underlying else this

/** Where the flow ends when [asked] is declined, or accepted with nothing left to do. */
internal fun endingOf(asked: PermissionFlowState.AwaitingExplanation, requiresFullAccess: Boolean): PermissionFlowState {
    val moment: ExplanationMoment = asked.moment.underlying
    if (moment == ExplanationMoment.PartialGrant) return partialOutcome(requiresFullAccess)
    val fact: NotGrantedReason? = if (asked.next != ExplanationNext.None) {
        null
    } else {
        when (moment) {
            ExplanationMoment.Restricted -> NotGrantedReason.Restricted
            ExplanationMoment.HardwareAbsent -> NotGrantedReason.HardwareAbsent
            is ExplanationMoment.ServiceDisabled -> NotGrantedReason.ServiceDisabled(moment.service)
            else -> null
        }
    }
    return PermissionFlowState.NotGranted(fact ?: NotGrantedReason.Declined(asked.moment))
}
