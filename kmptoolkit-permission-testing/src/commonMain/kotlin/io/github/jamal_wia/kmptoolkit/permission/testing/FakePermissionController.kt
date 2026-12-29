package io.github.jamal_wia.kmptoolkit.permission.testing

import io.github.jamal_wia.kmptoolkit.permission.DeviceService
import io.github.jamal_wia.kmptoolkit.permission.Permission
import io.github.jamal_wia.kmptoolkit.permission.PermissionAvailability
import io.github.jamal_wia.kmptoolkit.permission.PermissionController
import io.github.jamal_wia.kmptoolkit.permission.PermissionStatus
import io.github.jamal_wia.kmptoolkit.permission.RequestSurface
import io.github.jamal_wia.kmptoolkit.permission.canPrompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A [PermissionController] double that records what it was asked and answers whatever the test says.
 *
 * The real controllers cannot be driven from a unit test — one needs an activity showing a system
 * dialog, the other needs a device — so every interesting path through your own screens
 * (permanently denied, denied once, limited, revoked while you were backgrounded) is unreachable
 * without a double. This is that double, and it models the OS closely enough that a test passing
 * against it says something true:
 *
 * - **Any permission.** It works with every [Permission] — common ones in shared tests, and the
 *   platform ones (`AndroidPermission.ExactAlarm`, `IosPermission.Tracking`) in platform tests.
 * - **A request changes the status.** [request] returns the outcome scripted by [scriptRequest]
 *   *and* stores it, so the [check] that follows agrees with it — exactly as the OS would after the
 *   user answered the system UI.
 * - **A request that the OS would not show is not shown here either.** When the current status is
 *   [PermissionStatus.Granted], [PermissionStatus.PermanentlyDenied], [PermissionStatus.Restricted]
 *   or [PermissionStatus.Unavailable], [request] returns it untouched and ignores the script, as both
 *   real controllers do. From [PermissionStatus.Limited] nothing is shown unless [setRequestSurface] says
 *   otherwise: only some platforms and permissions can widen a limited grant, so a [scriptRequest] alone
 *   does not open a dialog over it.
 * - **Requests are serialized**, as the real controllers' are: a request made while another is in
 *   flight waits for it. Set [holdRequests] to keep a request suspended — to test what your code does
 *   while the system UI is up, or when it is cancelled then — and clear it to let them finish.
 * - **A cancelled request keeps the user's answer**, as both real controllers do: cancelling the
 *   caller of a request whose dialog is "up" ([holdRequests]) abandons the result, not the dialog, so
 *   the scripted outcome is stored when the hold is cleared, before any held request resumes, and the
 *   next [check] sees it. A status changed meanwhile (for example by [setStatus]) to one that shows no
 *   UI is left alone. A request cancelled while only queued stores nothing. A cancelled batch stores
 *   only the permission whose dialog was up; on Android the runtime permissions that shared that
 *   dialog are answered too, so use [setStatus] if a test needs that. Like the iOS controller, and
 *   unlike the Android one, the fake does not make the next request wait for a cancelled request's
 *   dialog.
 * - **"Ask every time" is opt-in.** [setMayPromptWhenPermanentlyDenied] makes a permanently denied
 *   permission one that still takes the scripted answer.
 * - **[observe] follows every change.** A flow from [observe] emits the current status and then every
 *   different status [setStatus], [request] or a changed [defaultStatus] produces — the double's
 *   stand-in for the user changing a permission in settings while the app was away.
 * - **The device is scripted apart from the grant.** [availability] answers what [setAvailability] or
 *   [defaultAvailability] says (a missing camera, location services switched off) and changes no status.
 * - **[requestSurface] agrees with [request].** A status that shows no system UI reads [RequestSurface.None];
 *   otherwise it is what [setRequestSurface] scripted, or else [RequestSurface.SystemDialog] from
 *   [PermissionStatus.NotDetermined] and [PermissionStatus.Denied] and [RequestSurface.None] from
 *   [PermissionStatus.Limited]. A permission scripted [RequestSurface.None] shows nothing when requested.
 * - **Recording is independent of the answer.** A call is recorded whatever it returns; the question a
 *   recording answers is "did my code ask?", not "did the user say yes?".
 *
 * ```kotlin
 * val controller = FakePermissionController()
 * controller.setStatus(CommonPermission.Microphone, PermissionStatus.Denied(explainFirst = true))
 *
 * val flow = PermissionRequestFlow(CommonPermission.Microphone, controller)
 *
 * assertEquals(
 *     PermissionFlowState.AwaitingExplanation(ExplanationMoment.AfterRefusal, ExplanationNext.SystemDialog),
 *     flow.start(),
 * )
 * assertEquals(listOf(CommonPermission.Microphone), controller.checks)
 * ```
 *
 * **Not thread-safe**, deliberately: the backing maps and lists are plain collections. Drive it from
 * one test dispatcher, as `runTest` does.
 *
 * @param defaultStatus what [check] answers for a permission no test has scripted. Defaults to
 *   [PermissionStatus.NotDetermined] — a fresh install, which is where most flows start.
 */
public class FakePermissionController(
    defaultStatus: PermissionStatus = PermissionStatus.NotDetermined,
) : PermissionController {

    /** What [check] answers for a permission no test has scripted. Changing it re-emits through [observe]. */
    public var defaultStatus: PermissionStatus = defaultStatus
        set(value) {
            field = value
            changed()
        }

    /** What [availability] answers for a permission no test has scripted. */
    public var defaultAvailability: PermissionAvailability = PermissionAvailability.Available

    /** Bumped on every change a status can observe; [observe] re-reads on each bump. */
    private val revision: MutableStateFlow<Long> = MutableStateFlow(0L)

    private val held: MutableStateFlow<Boolean> = MutableStateFlow(false)
    private val requestMutex: Mutex = Mutex()

    /** Answers of requests cancelled while their dialog was up, applied when the hold clears. */
    private val abandoned: MutableList<() -> Unit> = mutableListOf()

    private val statuses: MutableMap<Permission, PermissionStatus> = mutableMapOf()
    private val requestOutcomes: MutableMap<Permission, PermissionStatus> = mutableMapOf()
    private val availabilities: MutableMap<Permission, PermissionAvailability> = mutableMapOf()
    private val surfaces: MutableMap<Permission, RequestSurface> = mutableMapOf()
    private val promptingWhenDenied: MutableSet<Permission> = mutableSetOf()
    private val recordedAvailabilityChecks: MutableList<Permission> = mutableListOf()
    private val recordedServiceSettings: MutableList<DeviceService> = mutableListOf()
    private val recordedChecks: MutableList<Permission> = mutableListOf()
    private val recordedRequests: MutableList<Permission> = mutableListOf()
    private val recordedBatches: MutableList<List<Permission>> = mutableListOf()
    private val recordedSettings: MutableList<Permission> = mutableListOf()

    /** Every permission passed to [check] so far, oldest first. A snapshot. */
    public val checks: List<Permission> get() = recordedChecks.toList()

    /**
     * Every permission passed to the single-permission [request] so far, oldest first — including the
     * ones that returned without the system UI being shown. A snapshot.
     */
    public val requests: List<Permission> get() = recordedRequests.toList()

    /** Every collection passed to the batch [request] so far, each as a list in iteration order. A snapshot. */
    public val batchRequests: List<List<Permission>> get() = recordedBatches.toList()

    /** Every permission passed to [openSettings] so far, including calls that returned `false`. A snapshot. */
    public val openedSettings: List<Permission> get() = recordedSettings.toList()

    /** Every permission passed to [availability] so far, oldest first. A snapshot. */
    public val availabilityChecks: List<Permission> get() = recordedAvailabilityChecks.toList()

    /** Every service passed to [openServiceSettings] so far, including calls that returned `false`. A snapshot. */
    public val openedServiceSettings: List<DeviceService> get() = recordedServiceSettings.toList()

    /**
     * What [openServiceSettings] reports, for every service. iOS has no screen for
     * [DeviceService.Bluetooth] and always answers `false` for it: set this to `false` to test that.
     */
    public var serviceSettingsAvailable: Boolean = true

    /**
     * What [openSettings] reports. Set it to `false` to exercise the rare device where no settings
     * screen can be opened — a path a real controller can produce and most UIs forget.
     */
    public var settingsAvailable: Boolean = true

    /**
     * While `true`, every request that would show system UI suspends — as if it were on screen — after being recorded
     * and before its outcome is applied. Setting it back to `false` lets held requests finish, in order.
     *
     * A request cancelled while held still has its outcome stored when this is set back to `false`
     * (before any held request resumes), unless the status meanwhile shows no UI: the user's answer is
     * not lost with the caller, as on a real device. Of a cancelled batch only the permission whose
     * dialog was up is stored; a request cancelled while only queued stores nothing.
     */
    public var holdRequests: Boolean
        get() = held.value
        set(value) {
            if (!value) {
                val pending: List<() -> Unit> = abandoned.toList()
                abandoned.clear()
                pending.forEach { settle -> settle() }
            }
            held.value = value
        }

    /**
     * Sets the status [check] reports for [permission] from now on — also how you model a permission
     * changed in settings while your app was backgrounded.
     */
    public fun setStatus(permission: Permission, status: PermissionStatus) {
        statuses[permission] = status
        changed()
    }

    /**
     * Sets what every subsequent [request] for [permission] resolves to, standing in for the user's
     * answer to the system UI. From [PermissionStatus.Limited] it applies only with a [setRequestSurface] other
     * than [RequestSurface.None]. Without a script, a request from [PermissionStatus.NotDetermined] or
     * [PermissionStatus.Denied] resolves to [PermissionStatus.Granted], because a test that does not
     * care about the answer is nearly always testing the happy path.
     */
    public fun scriptRequest(permission: Permission, outcome: PermissionStatus) {
        requestOutcomes[permission] = outcome
    }

    /**
     * Sets what [availability] reports for [permission] from now on. The status is left alone: the grant and the
     * device are independent, as on Android, where location can be granted with the location services off. iOS
     * instead reports a location permission as refused while the services are off: to test that shape, also
     * [setStatus] to [PermissionStatus.PermanentlyDenied] (and back when they are on) and script the availability
     * with `readsAsRefusal = true`, as the iOS controller does. Each permission is scripted
     * on its own, although a real device shares one switch between several.
     */
    public fun setAvailability(permission: Permission, availability: PermissionAvailability) {
        availabilities[permission] = availability
    }

    /**
     * Sets what a request for [permission] puts on screen, for every status that shows system UI:
     * [RequestSurface.SystemScreen] for a special access, [RequestSurface.None] for a request that shows
     * nothing. A status that shows none ([PermissionStatus.Granted], [PermissionStatus.PermanentlyDenied],
     * [PermissionStatus.Restricted], [PermissionStatus.Unavailable]) reads [RequestSurface.None] regardless.
     * From [PermissionStatus.Limited] nothing shows unless this says so — a surface other than `None` models a
     * platform that can widen the grant there, and without a [scriptRequest] the grant stays limited.
     */
    public fun setRequestSurface(permission: Permission, surface: RequestSurface) {
        surfaces[permission] = surface
    }

    /** Drops every recording, leaving every scripted status and outcome in place. */
    public fun clearRecordings() {
        recordedChecks.clear()
        recordedRequests.clear()
        recordedBatches.clear()
        recordedSettings.clear()
        recordedAvailabilityChecks.clear()
        recordedServiceSettings.clear()
    }

    /**
     * Sets whether [permission] behaves as an Android runtime permission does after "Ask every time": with
     * `true`, [mayPromptWhenPermanentlyDenied] answers `true` and a request from
     * [PermissionStatus.PermanentlyDenied] resolves to what [scriptRequest] says; without a script the
     * status stays, as with a real permanent denial. `false` by default. [requestSurface] is unaffected.
     */
    public fun setMayPromptWhenPermanentlyDenied(permission: Permission, mayPrompt: Boolean) {
        if (mayPrompt) promptingWhenDenied += permission else promptingWhenDenied -= permission
    }

    override fun mayPromptWhenPermanentlyDenied(permission: Permission): Boolean = permission in promptingWhenDenied

    override suspend fun check(permission: Permission): PermissionStatus {
        recordedChecks += permission
        return statusOf(permission)
    }

    override suspend fun request(permission: Permission): PermissionStatus {
        recordedRequests += permission
        return requestMutex.withLock { answer(permission) }
    }

    override suspend fun request(permissions: Collection<Permission>): Map<Permission, PermissionStatus> {
        recordedBatches += permissions.toList()
        val distinct: List<Permission> = permissions.distinct()
        return requestMutex.withLock {
            val answers: MutableMap<Permission, PermissionStatus> = LinkedHashMap()
            for (permission: Permission in distinct) {
                // A cancel inside answer keeps only the answer of the permission whose dialog was up.
                answers[permission] = answer(permission)
            }
            answers
        }
    }

    /** Not recorded in [checks]: observing is not a call a screen makes on purpose, it is a subscription. */
    override fun observe(permission: Permission): Flow<PermissionStatus> =
        revision.map { statusOf(permission) }.distinctUntilChanged()

    override fun openSettings(permission: Permission): Boolean {
        recordedSettings += permission
        return settingsAvailable
    }

    override suspend fun availability(permission: Permission): PermissionAvailability {
        recordedAvailabilityChecks += permission
        return availabilities[permission] ?: defaultAvailability
    }

    /** Answers from the [status] passed in, as the real controllers do; nothing is recorded. */
    override fun requestSurface(permission: Permission, status: PermissionStatus): RequestSurface {
        val mayShow: Boolean = status.canPrompt || status is PermissionStatus.Limited
        if (!mayShow) return RequestSurface.None
        return surfaces[permission] ?: if (status.canPrompt) RequestSurface.SystemDialog else RequestSurface.None
    }

    override fun openServiceSettings(service: DeviceService): Boolean {
        recordedServiceSettings += service
        return serviceSettingsAvailable
    }

    private suspend fun answer(permission: Permission): PermissionStatus {
        val current: PermissionStatus = statusOf(permission)
        if (!showsUi(permission, current)) return current
        try {
            held.first { holding -> !holding }
        } catch (cancelled: CancellationException) {
            keepAnswer { settle(permission) }
            throw cancelled
        }
        return settle(permission)
    }

    private fun showsUi(permission: Permission, current: PermissionStatus): Boolean =
        requestSurface(permission, current) != RequestSurface.None ||
            (current == PermissionStatus.PermanentlyDenied && mayPromptWhenPermanentlyDenied(permission))

    /** Stores the scripted outcome when the status still asks for the system UI; otherwise returns it untouched. */
    private fun settle(permission: Permission): PermissionStatus {
        val current: PermissionStatus = statusOf(permission)
        if (!showsUi(permission, current)) return current
        // An unscripted dialog over a limited grant leaves it as it was.
        val outcome: PermissionStatus = requestOutcomes[permission]
            ?: if (current == PermissionStatus.Limited || current == PermissionStatus.PermanentlyDenied) {
                return current
            } else {
                PermissionStatus.Granted
            }
        statuses[permission] = outcome
        changed()
        return outcome
    }

    /** A caller was cancelled with its dialog up: the answer still lands, when the hold clears. */
    private fun keepAnswer(settle: () -> Unit) {
        if (held.value) abandoned += settle else settle()
    }

    private fun statusOf(permission: Permission): PermissionStatus = statuses[permission] ?: defaultStatus

    private fun changed() {
        revision.update { it + 1 }
    }
}
