package io.github.jamal_wia.kmptoolkit.permission

/**
 * Where a [PermissionRequestFlow] currently stands.
 *
 * [AwaitingExplanation] is a question asked of you: the flow will not move until your UI shows
 * something and reports back. [Requesting] means the OS has the screen, [AwaitingReturnFromSettings]
 * that the user was sent to a system screen. [Idle], [Granted], [Limited] and [NotGranted] are resting
 * points where nothing is pending.
 *
 * The states carry no text: *whether* to explain is decided here, *what to say* is copy the consuming
 * app owns. See `docs/01-architecture.md`.
 *
 * A state can be saved as a string ([toSavedString]) and read back ([fromSavedString]).
 */
public sealed interface PermissionFlowState {

    /** Nothing is pending and nothing was decided. */
    public data object Idle : PermissionFlowState

    /**
     * The system UI of [surface] is on screen. Show nothing of your own until it resolves.
     */
    public data class Requesting(public val surface: RequestSurface) : PermissionFlowState

    /**
     * Show your own explanation for [moment], then call [PermissionRequestFlow.explanationAccepted]
     * or [PermissionRequestFlow.explanationDeclined]. [next] says what accepting will do.
     */
    public data class AwaitingExplanation(
        public val moment: ExplanationMoment,
        public val next: ExplanationNext,
    ) : PermissionFlowState

    /**
     * The user was sent to a system screen for [trip]. Call [PermissionRequestFlow.refresh] when your
     * screen is back in the foreground.
     */
    public data class AwaitingReturnFromSettings(public val trip: ExplanationMoment) : PermissionFlowState

    /** The permission is granted. Proceed with whatever needed it. */
    public data object Granted : PermissionFlowState

    /**
     * The permission is usable, but narrower than asked for. Proceed with what the narrower grant
     * allows. A flow built with `requiresFullAccess` ends at [NotGranted] instead.
     */
    public data object Limited : PermissionFlowState

    /**
     * The flow ended without a usable grant, for [reason]. It stays until
     * [PermissionRequestFlow.start] or [PermissionRequestFlow.reset], or until the permission is found
     * granted by [PermissionRequestFlow.refresh].
     */
    public data class NotGranted(public val reason: NotGrantedReason) : PermissionFlowState

    public companion object {

        /**
         * Reads back a state written by [toSavedString].
         *
         * @return `null` for any string [toSavedString] did not produce.
         */
        public fun fromSavedString(value: String): PermissionFlowState? = decodeFlowState(value)
    }
}

/**
 * This state as a stable, versioned string, for saved instance state.
 *
 * A [PermissionFlowState.Requesting] cannot outlive the process that shows the system UI, so it is
 * saved as what remains afterwards: a dialog as [PermissionFlowState.Idle], a system screen as
 * [PermissionFlowState.AwaitingReturnFromSettings] for
 * [ExplanationMoment.BeforeSettingsScreen].
 */
public fun PermissionFlowState.toSavedString(): String = encodeFlowState(this)
