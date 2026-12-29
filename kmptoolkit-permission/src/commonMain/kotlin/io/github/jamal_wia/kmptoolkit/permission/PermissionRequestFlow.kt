package io.github.jamal_wia.kmptoolkit.permission

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The check → explain → request → settings decision for one [Permission], as an explicit state
 * machine and nothing else.
 *
 * A [PermissionController] alone leaves the interesting part to the caller: code calls `request()`,
 * gets [PermissionStatus.PermanentlyDenied] back, and shows nothing, so the user taps a button that
 * will never work again. This type is that missing part, testable because it has no UI in it.
 *
 * **Headless by design.** It decides *when* the user should be told something; it never decides the
 * words. Observe [state], render your own explanation for
 * [PermissionFlowState.AwaitingExplanation], and report the answer with [explanationAccepted] or
 * [explanationDeclined]. Which moments stop the flow is the [policy].
 *
 * ```kotlin
 * val flow = PermissionRequestFlow(CommonPermission.Microphone, controller)
 *
 * // On a "record" tap:
 * when (val state = flow.start()) {
 *     PermissionFlowState.Granted, PermissionFlowState.Limited -> startRecording()
 *     is PermissionFlowState.AwaitingExplanation -> showExplanation(state.moment, state.next)
 *     else -> Unit
 * }
 * ```
 *
 * ## What the flow reads
 *
 * A "fresh read" is [PermissionController.check], [PermissionController.availability] and
 * [PermissionController.requestSurface]. The first row that matches is the obstacle:
 *
 * | Condition | Obstacle |
 * |---|---|
 * | status `Unavailable` | unavailable |
 * | hardware absent (unless the policy ignores it) | hardware |
 * | status `Restricted` | restricted |
 * | a service off, status usable or `PermanentlyDenied` (unless ignored) | service |
 * | a service off that reads as refusal ([PermissionAvailability.ServiceDisabled.readsAsRefusal]), status not usable, whatever the policy | service |
 * | notification channel or its group off, status usable (unless ignored) | channel |
 * | status `Granted` | none |
 * | status `Limited` | partial grant |
 * | status `PermanentlyDenied`, or nothing would show | settings only |
 * | a request would open a system screen | settings screen |
 * | status `NotDetermined` | first request |
 * | status `Denied` | refused once |
 *
 * The [policy] turns the obstacle into an [PermissionFlowState.AwaitingExplanation], a
 * [PermissionFlowState.NotGranted], [PermissionFlowState.Granted] / [PermissionFlowState.Limited], or
 * a system request straight away.
 *
 * ## Transitions
 *
 * | From | Event | To |
 * |---|---|---|
 * | `Requesting` | any method | unchanged |
 * | any other but `AwaitingReturnFromSettings` | `start()` | what the fresh read decides; a request goes to `Requesting`, then the answer |
 * | `AwaitingExplanation(StillMissingAfterSettings)` | `start()`, the same obstacle | the same question |
 * | `AwaitingReturnFromSettings` | `start()` | as `refresh()`, except that where a request is what is left it is made |
 * | `AwaitingReturnFromSettings` | `start()` / `refresh()`, still settings only, `PermanentlyDenied` and [PermissionController.mayPromptWhenPermanentlyDenied] | `Requesting(SystemDialog)`, then the answer; `PermanentlyDenied` again is still missing after settings |
 * | that `Requesting` | caller cancelled, or the controller throws | still missing after settings, per the policy; the exception reaches the caller |
 * | any but `Requesting` | `start()` ending at `NotGranted(PermanentlyDenied)`, `mayPromptWhenPermanentlyDenied` | `Requesting(SystemDialog)`, then the answer |
 * | `AwaitingExplanation` | `explanationAccepted()`, the obstacle changed | what the fresh read decides |
 * | `AwaitingExplanation`, next `SystemDialog` / `SystemScreen` | `explanationAccepted()` | `Requesting`, then the answer |
 * | `AwaitingExplanation`, next `AppSettings` / `ServiceSettings` | `explanationAccepted()` | `AwaitingReturnFromSettings`, and the screen is opened; if it cannot be, `NotGranted(SettingsUnavailable)` |
 * | `AwaitingExplanation`, next `None` | `explanationAccepted()` | the ending of the moment |
 * | `AwaitingExplanation` | `explanationDeclined()` | the ending of the moment |
 * | `Requesting` | answer usable | `Granted` / `Limited`, or what a missing service or hardware decides |
 * | `Requesting` | answer `PermanentlyDenied` | as for "settings only", or for a service or hardware found missing |
 * | `Requesting` | answer `Restricted` / `Unavailable` | as for that obstacle |
 * | `Requesting(SystemDialog)` | answer refused or none | `NotGranted(RefusedInSystemUi)` |
 * | `Requesting(SystemScreen)` | answer refused or none | still missing after settings, per the policy |
 * | `Requesting(SystemDialog)` | caller cancelled, or the controller throws | `Idle`; the exception reaches the caller |
 * | `Requesting(SystemScreen)` | caller cancelled, or the controller throws | `AwaitingReturnFromSettings(BeforeSettingsScreen)`; the exception reaches the caller |
 * | `AwaitingReturnFromSettings` | `refresh()`, the same obstacle | `AwaitingExplanation(StillMissingAfterSettings)` or `NotGranted(StillMissingAfterSettings)`; a partial grant rests at `Limited` unless full access is required |
 * | `AwaitingReturnFromSettings` | `refresh()`, otherwise | what the fresh read decides; `Idle` where that would be a request |
 * | `AwaitingExplanation` | `refresh()`, the same obstacle | unchanged |
 * | `AwaitingExplanation` | `refresh()`, the obstacle changed | what the fresh read decides; `Idle` where that would be a request |
 * | `Idle` | `refresh()`, usable and nothing blocks it | `Granted` / `Limited` (`NotGranted(PartialOnly)` if full access is required), else unchanged |
 * | `Granted` / `Limited` | `refresh()` | the current grant; `Idle` if revoked or blocked |
 * | `NotGranted` | `refresh()` | `Granted` / `Limited` if now usable; `Idle` if the reason was a fact (`Restricted`, `HardwareAbsent`, `ServiceDisabled`, `NotificationChannelDisabled`, `Unavailable`) that no longer holds; else unchanged |
 * | any but `Requesting` | `reset()` | `Idle` |
 * | `Idle` | `restore(saved)` | `saved` |
 *
 * The **ending** of a moment is `Limited` (or `NotGranted(PartialOnly)`) for a partial grant, the
 * fact itself (`Restricted`, `HardwareAbsent`, `ServiceDisabled`) where nothing could be done, and
 * `NotGranted(Declined(moment))` otherwise.
 *
 * [refresh] shows system UI in one case only, once per return from Settings: a permission that may
 * still prompt although it reads [PermissionStatus.PermanentlyDenied] ("Ask every time" on Android) is
 * asked before the flow reports it still missing. Do not cancel that call because the screen paused:
 * the dialog itself pauses it. [refresh] never discards a decision the user made: a
 * [PermissionFlowState.NotGranted] stays until [start] or [reset], unless the permission was granted
 * meanwhile or the fact it reports is gone. Every method that does not apply to the current state is a no-op returning the unchanged
 * state, because taps and lifecycle callbacks arrive out of order and twice.
 *
 * If a read of the platform throws, or its caller is cancelled during it, the state is unchanged and
 * the exception reaches the caller.
 *
 * **Concurrency.** Every transition that follows a suspension publishes only if the state is still the
 * one it started from (a compare-and-set on the identity of the last publish, not on its value), so a
 * stale result never overwrites a newer state: the newer state wins and is what the call returns. The
 * one exception serves the user: when a [refresh] returns the flow to [PermissionFlowState.Idle] while
 * [start] or [explanationAccepted] is reading, the tap is not lost; it reads again and goes on. A
 * double-tapped button asks once. Two flows for one permission can each show an explanation; the
 * second one to be accepted reads the grant the first obtained and asks nothing.
 *
 * The instance is cheap and holds no platform resource.
 *
 * @param permission the single permission this flow is about. A flow is deliberately not a batch: the
 *   decisions differ per permission.
 * @param controller the platform engine it drives.
 * @param policy which moments stop for an explanation.
 * @param requiresFullAccess a [PermissionStatus.Limited] grant is not enough for this feature: the
 *   flow ends at [NotGrantedReason.PartialOnly] instead of [PermissionFlowState.Limited].
 */
public class PermissionRequestFlow(
    public val permission: Permission,
    private val controller: PermissionController,
    public val policy: ExplanationPolicy = ExplanationPolicy(),
    public val requiresFullAccess: Boolean = false,
) {

    /**
     * What is published: the state plus the identity of this very publish. A plain class, not a data
     * class, so `compareAndSet` on the flow compares identity and a round trip back to an equal state
     * is still a different value (the ABA case a value compare cannot see).
     */
    private class Published(val state: PermissionFlowState, val byRefresh: Boolean = false)

    /** One fresh read of the platform. */
    private class Reading(
        val status: PermissionStatus,
        val availability: PermissionAvailability,
        val obstacle: Obstacle,
    )

    private val mutableState: MutableStateFlow<Published> =
        MutableStateFlow(Published(PermissionFlowState.Idle))

    /**
     * The current state, observable.
     *
     * Starts at [PermissionFlowState.Idle]: construction asks the OS nothing.
     */
    public val state: StateFlow<PermissionFlowState> = StateOf(mutableState)

    /**
     * Runs the decision from the top, on a user's tap: finishes at once, stops for an explanation, or
     * shows the system UI. The other methods that can show it are [explanationAccepted] and, on the
     * return from Settings only, [refresh].
     *
     * Where the policy sends nobody to Settings (`settingsOnly = false`) and the permission may prompt
     * although permanently denied, the tap asks once; an unchanged denial ends where it would have.
     *
     * @return the state reached.
     */
    public suspend fun start(): PermissionFlowState = onTap { before: Published ->
        val current: PermissionFlowState = before.state
        if (current is PermissionFlowState.Requesting) return@onTap current
        val reading: Reading = read()
        if (current is PermissionFlowState.AwaitingReturnFromSettings && asksAgain(current.trip, reading)) {
            return@onTap askAgain(before, current.trip, reading)
        }
        val decision: Decision = when {
            current is PermissionFlowState.AwaitingReturnFromSettings -> afterTrip(current.trip, reading)
            current is PermissionFlowState.AwaitingExplanation && current.stillMissingStands(reading) ->
                Decision.Show(current.copy(next = reading.obstacle.next))
            else -> decisionFor(reading.obstacle)
        }
        when (decision) {
            is Decision.Show -> if (asksOnTap(decision, reading)) {
                prompt(before, RequestSurface.SystemDialog)
            } else {
                moveFrom(before, decision.state)
            }
            is Decision.Prompt -> prompt(before, decision.surface)
        }
    }

    /**
     * The user saw the explanation and agreed: does what [ExplanationNext] announced, after reading
     * the platform again. If the obstacle changed meanwhile, shows the new state instead.
     *
     * A no-op unless the flow is in [PermissionFlowState.AwaitingExplanation].
     */
    public suspend fun explanationAccepted(): PermissionFlowState {
        val tapped: Published = mutableState.value
        val asked: PermissionFlowState.AwaitingExplanation =
            tapped.state as? PermissionFlowState.AwaitingExplanation ?: return tapped.state
        return onTap(tapped) { before: Published -> accept(asked, before) }
    }

    /** One attempt at accepting [asked] over [before]; `null` when [before] was superseded. */
    private suspend fun accept(
        asked: PermissionFlowState.AwaitingExplanation,
        before: Published,
    ): PermissionFlowState? {
        val reading: Reading = read()
        val fresh: PermissionFlowState = when (val decision: Decision = decisionFor(reading.obstacle)) {
            is Decision.Prompt -> return prompt(before, decision.surface)
            is Decision.Show -> decision.state
        }
        val moment: ExplanationMoment = asked.moment.underlying
        if (fresh !is PermissionFlowState.AwaitingExplanation || reading.obstacle.moment != moment) {
            return moveFrom(before, fresh)
        }
        return when (fresh.next) {
            ExplanationNext.SystemDialog -> prompt(before, RequestSurface.SystemDialog)
            ExplanationNext.SystemScreen -> prompt(before, RequestSurface.SystemScreen)
            ExplanationNext.AppSettings -> leaveFor(before, moment) { controller.openSettings(permission) }
            ExplanationNext.ServiceSettings -> {
                val service: DeviceService = (moment as ExplanationMoment.ServiceDisabled).service
                leaveFor(before, moment) { controller.openServiceSettings(service) }
            }
            ExplanationNext.None ->
                moveFrom(before, endingOf(asked.copy(next = ExplanationNext.None), requiresFullAccess))
        }
    }

    /**
     * The user declined the explanation: the flow ends, with no system UI.
     *
     * A no-op unless the flow is in [PermissionFlowState.AwaitingExplanation].
     */
    public fun explanationDeclined(): PermissionFlowState {
        while (true) {
            val current: Published = mutableState.value
            val asked: PermissionFlowState.AwaitingExplanation =
                current.state as? PermissionFlowState.AwaitingExplanation ?: return current.state
            val next: PermissionFlowState = endingOf(asked, requiresFullAccess)
            if (mutableState.compareAndSet(current, Published(next))) return next
        }
    }

    /**
     * Brings the state up to date with the OS: for coming back to the foreground. It shows no system UI,
     * with one exception: on the return from Settings, a permission that still reads
     * [PermissionStatus.PermanentlyDenied] but may prompt
     * ([PermissionController.mayPromptWhenPermanentlyDenied]) is requested once, and this suspends until
     * that is answered. Resolves a pending settings trip, follows grants and revocations made elsewhere, and
     * keeps a [PermissionFlowState.NotGranted] the user chose.
     *
     * A no-op while [PermissionFlowState.Requesting].
     */
    public suspend fun refresh(): PermissionFlowState {
        val before: Published = mutableState.value
        val current: PermissionFlowState = before.state
        if (current is PermissionFlowState.Requesting) return current
        val reading: Reading = read()
        if (current is PermissionFlowState.AwaitingReturnFromSettings && asksAgain(current.trip, reading)) {
            return askAgain(before, current.trip, reading) ?: mutableState.value.state
        }
        val next: PermissionFlowState? = when (current) {
            PermissionFlowState.Idle -> currentGrant(reading)
            PermissionFlowState.Granted, PermissionFlowState.Limited ->
                currentGrant(reading) ?: PermissionFlowState.Idle
            is PermissionFlowState.NotGranted ->
                currentGrant(reading)?.takeIf { it !is PermissionFlowState.NotGranted }
                    ?: PermissionFlowState.Idle.takeIf { current.reason.isGone(reading) }
            is PermissionFlowState.AwaitingExplanation -> revalidated(current, reading)
            is PermissionFlowState.AwaitingReturnFromSettings -> shown(afterTrip(current.trip, reading))
            is PermissionFlowState.Requesting -> null
        }
        val moved: PermissionFlowState? = next?.let { moveFrom(before, it, byRefresh = true) }
        return moved ?: mutableState.value.state
    }

    /**
     * Forgets everything this flow decided and returns to [PermissionFlowState.Idle], asking the OS
     * nothing. A no-op while [PermissionFlowState.Requesting].
     */
    public fun reset(): PermissionFlowState =
        moveWhen(PermissionFlowState.Idle) { it !is PermissionFlowState.Requesting }

    /**
     * Puts a saved state back into a new flow. Follow with [refresh], which checks it against the OS.
     *
     * A [PermissionFlowState.Requesting] is restored as [toSavedString] would save it. A no-op unless
     * the flow is [PermissionFlowState.Idle].
     */
    public fun restore(saved: PermissionFlowState): PermissionFlowState =
        moveWhen(settledForSaving(saved)) { it == PermissionFlowState.Idle }

    private suspend fun read(): Reading = readingOf(controller.check(permission))

    private suspend fun readingOf(status: PermissionStatus): Reading {
        val availability: PermissionAvailability = controller.availability(permission)
        val surface: RequestSurface = controller.requestSurface(permission, status)
        return Reading(status, availability, classify(status, availability, surface, policy))
    }

    private fun decisionFor(obstacle: Obstacle): Decision = decide(obstacle, policy, requiresFullAccess)

    /** What a settings trip for [trip] came to. A [Decision.Prompt] means nothing is pending any more. */
    private fun afterTrip(trip: ExplanationMoment, reading: Reading): Decision {
        if (reading.obstacle.moment != trip) return decisionFor(reading.obstacle)
        val stillMissing: PermissionFlowState = when {
            policy.stillMissingAfterSettings -> PermissionFlowState.AwaitingExplanation(
                ExplanationMoment.StillMissingAfterSettings(trip),
                reading.obstacle.next,
            )
            trip == ExplanationMoment.PartialGrant && !requiresFullAccess -> PermissionFlowState.Limited
            else -> PermissionFlowState.NotGranted(NotGrantedReason.StillMissingAfterSettings(trip))
        }
        return Decision.Show(stillMissing)
    }

    /**
     * A tap that would only end at "permanently denied", with a policy that sends nobody to Settings, for
     * a permission that may still prompt: the app may have sent the user there itself, and picked "Ask
     * every time" leaves the status as it was. Only for [start]: [refresh] stays silent, so no loop.
     */
    private fun asksOnTap(decision: Decision.Show, reading: Reading): Boolean =
        decision.state == PermissionFlowState.NotGranted(NotGrantedReason.PermanentlyDenied) &&
            reading.status == PermissionStatus.PermanentlyDenied &&
            controller.mayPromptWhenPermanentlyDenied(permission)

    /**
     * Whether a return from Settings for [trip] leaves something only asking can tell: "Ask every time"
     * reads like the permanent denial that sent the user there.
     */
    private fun asksAgain(trip: ExplanationMoment, reading: Reading): Boolean =
        trip == ExplanationMoment.SettingsOnly &&
            reading.obstacle == Obstacle.SettingsOnly &&
            reading.status == PermissionStatus.PermanentlyDenied &&
            controller.mayPromptWhenPermanentlyDenied(permission)

    /**
     * The one request of a return from Settings. A request that ends without an answer still ends the
     * trip as still missing: left at `AwaitingReturnFromSettings`, the next resume would ask again, and
     * the dialog itself causes one. `null` when [from] was superseded.
     */
    private suspend fun askAgain(from: Published, trip: ExplanationMoment, reading: Reading): PermissionFlowState? =
        prompt(
            from = from,
            surface = RequestSurface.SystemDialog,
            unanswered = shown(afterTrip(trip, reading)),
            answered = { answer: PermissionStatus ->
                if (answer == PermissionStatus.PermanentlyDenied) {
                    shown(afterTrip(trip, readingOf(answer)))
                } else {
                    afterAnswer(answer, RequestSurface.SystemDialog)
                }
            },
        )

    /** A decision as [refresh] may apply it: never a request. */
    private fun shown(decision: Decision): PermissionFlowState = when (decision) {
        is Decision.Show -> decision.state
        is Decision.Prompt -> PermissionFlowState.Idle
    }

    /** The grant as it rests now, or `null` when it is not usable or something else blocks it. */
    private fun currentGrant(reading: Reading): PermissionFlowState? = when {
        !reading.status.isUsable -> null
        reading.obstacle == Obstacle.Usable -> PermissionFlowState.Granted
        reading.obstacle is Obstacle.Partial -> partialOutcome(requiresFullAccess)
        else -> null
    }

    /** A fact about the device or its policy that [reading] no longer shows. A user's decision is not one. */
    private fun NotGrantedReason.isGone(reading: Reading): Boolean = when (this) {
        NotGrantedReason.Restricted -> reading.status != PermissionStatus.Restricted
        NotGrantedReason.Unavailable -> reading.status != PermissionStatus.Unavailable
        NotGrantedReason.HardwareAbsent -> reading.availability != PermissionAvailability.HardwareAbsent
        is NotGrantedReason.ServiceDisabled ->
            (reading.availability as? PermissionAvailability.ServiceDisabled)?.service != service
        is NotGrantedReason.NotificationChannelDisabled ->
            (reading.availability as? PermissionAvailability.NotificationChannelDisabled)?.groupBlocked != groupBlocked
        else -> false
    }

    /**
     * A "still missing" question stands as long as what it is about does, even where the policy would
     * by now ask the system directly or word it as the plain moment.
     */
    private fun PermissionFlowState.AwaitingExplanation.stillMissingStands(reading: Reading): Boolean =
        moment is ExplanationMoment.StillMissingAfterSettings && reading.obstacle.moment == moment.underlying

    /**
     * The explanation [asked] checked against [reading]; `null` when it stands as published. Not
     * publishing an equal one keeps a refresh on resume from swallowing the user's tap on it.
     */
    private fun revalidated(asked: PermissionFlowState.AwaitingExplanation, reading: Reading): PermissionFlowState? {
        if (asked.stillMissingStands(reading)) {
            return asked.copy(next = reading.obstacle.next).takeIf { it != asked }
        }
        return shown(decisionFor(reading.obstacle)).takeIf { it != asked }
    }

    /** Publishes the settings trip first, so that a double tap opens one screen, then opens it. */
    private inline fun leaveFor(from: Published, trip: ExplanationMoment, open: () -> Boolean): PermissionFlowState? {
        val away = Published(PermissionFlowState.AwaitingReturnFromSettings(trip))
        if (!mutableState.compareAndSet(from, away)) return null
        if (open()) return mutableState.value.state
        return moveFrom(away, PermissionFlowState.NotGranted(NotGrantedReason.SettingsUnavailable))
            ?: mutableState.value.state
    }

    /**
     * Shows the system UI and maps the answer. [PermissionFlowState.Requesting] is published before
     * suspending, and only over the state the caller observed; `null` when that state was superseded.
     * [unanswered] replaces it when the request ends without an answer, [answered] maps the answer.
     */
    private suspend fun prompt(
        from: Published,
        surface: RequestSurface,
        unanswered: PermissionFlowState = settledForSaving(PermissionFlowState.Requesting(surface)),
        answered: suspend (PermissionStatus) -> PermissionFlowState = { answer -> afterAnswer(answer, surface) },
    ): PermissionFlowState? {
        val requesting = Published(PermissionFlowState.Requesting(surface))
        if (!mutableState.compareAndSet(from, requesting)) return null
        val next: PermissionFlowState = try {
            answered(controller.request(permission))
        } catch (failure: Throwable) {
            // Nothing was decided and nobody is left to receive an answer; left at Requesting, the flow
            // could never move again. A system screen outlives its caller, so it stays a pending trip.
            mutableState.compareAndSet(requesting, Published(unanswered))
            throw failure
        }
        return moveFrom(requesting, next) ?: mutableState.value.state
    }

    /** An answer is respected: it never leads straight back into an explanation of the same refusal. */
    private suspend fun afterAnswer(answer: PermissionStatus, surface: RequestSurface): PermissionFlowState =
        when (answer) {
            is PermissionStatus.Granted, is PermissionStatus.Limited -> {
                val obstacle: Obstacle = readingOf(answer).obstacle
                if (obstacle is Obstacle.Partial) {
                    partialOutcome(requiresFullAccess)
                } else {
                    shown(decisionFor(obstacle))
                }
            }
            // Read again: iOS answers "denied" for a location asked while Location Services are off.
            is PermissionStatus.PermanentlyDenied -> shown(decisionFor(readingOf(answer).obstacle))
            is PermissionStatus.Restricted -> shown(decisionFor(Obstacle.Restricted))
            is PermissionStatus.Unavailable -> shown(decisionFor(Obstacle.Unavailable))
            is PermissionStatus.Denied, is PermissionStatus.NotDetermined -> when {
                surface != RequestSurface.SystemScreen ->
                    PermissionFlowState.NotGranted(NotGrantedReason.RefusedInSystemUi)
                policy.stillMissingAfterSettings -> PermissionFlowState.AwaitingExplanation(
                    ExplanationMoment.StillMissingAfterSettings(ExplanationMoment.BeforeSettingsScreen),
                    ExplanationNext.SystemScreen,
                )
                else -> PermissionFlowState.NotGranted(
                    NotGrantedReason.StillMissingAfterSettings(ExplanationMoment.BeforeSettingsScreen),
                )
            }
        }

    /**
     * Publishes [next] only if nothing was published since [before]; `null` when something was. An
     * explanation equal to the one on screen is not published again, so it keeps its identity and an
     * accept already in flight for it still lands.
     */
    private fun moveFrom(before: Published, next: PermissionFlowState, byRefresh: Boolean = false): PermissionFlowState? {
        if (next is PermissionFlowState.AwaitingExplanation && next == before.state) {
            return next.takeIf { mutableState.value === before }
        }
        return next.takeIf { mutableState.compareAndSet(before, Published(next, byRefresh)) }
    }

    /**
     * Runs [attempt] for a user's tap over [tapped]. A [refresh] that returned the flow to `Idle`
     * meanwhile decided nothing the tap should yield to, so the attempt is made once more over it.
     * Anything else that was published meanwhile wins.
     */
    private inline fun onTap(
        tapped: Published = mutableState.value,
        attempt: (Published) -> PermissionFlowState?,
    ): PermissionFlowState {
        attempt(tapped)?.let { return it }
        val newer: Published = mutableState.value
        if (!newer.byRefresh || newer.state != PermissionFlowState.Idle) return newer.state
        return attempt(newer) ?: mutableState.value.state
    }

    /**
     * Atomically moves to [next] when the *current* state satisfies [allowed]; otherwise returns the
     * state as it is. The check and the write are one compare-and-set, so a concurrent [start] that
     * has just published `Requesting` can never be overwritten by a transition that checked earlier.
     */
    private inline fun moveWhen(next: PermissionFlowState, allowed: (PermissionFlowState) -> Boolean): PermissionFlowState {
        while (true) {
            val current: Published = mutableState.value
            if (!allowed(current.state)) return current.state
            if (mutableState.compareAndSet(current, Published(next))) return next
        }
    }

    /**
     * The read-only view of [mutableState] as plain states. It re-emits only when the state itself
     * changes, so a publish of an equal state (which has a new identity) is not seen as a change by
     * collectors, exactly like a `StateFlow` of the states would behave.
     */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class StateOf(private val source: StateFlow<Published>) : StateFlow<PermissionFlowState> {
        override val value: PermissionFlowState get() = source.value.state

        override val replayCache: List<PermissionFlowState> get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<PermissionFlowState>): Nothing {
            var last: PermissionFlowState? = null
            source.collect { published: Published ->
                val next: PermissionFlowState = published.state
                if (next != last) {
                    last = next
                    collector.emit(next)
                }
            }
        }
    }
}
