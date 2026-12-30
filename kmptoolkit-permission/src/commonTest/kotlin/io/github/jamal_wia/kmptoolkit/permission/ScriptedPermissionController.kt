package io.github.jamal_wia.kmptoolkit.permission

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * A scriptable [PermissionController] for the flow tests.
 *
 * Deliberately not `kmptoolkit-permission-testing`'s `FakePermissionController`, even though the two
 * are close relatives: depending on that artifact from this module's own tests would be a project
 * dependency cycle, and — more usefully — it would mean the state machine were tested through a
 * fixture whose own behavior is asserted elsewhere. This one does exactly what each test says and
 * nothing more.
 */
internal class ScriptedPermissionController(
    var status: PermissionStatus = PermissionStatus.NotDetermined,
    var requestOutcome: PermissionStatus = PermissionStatus.Granted,
) : PermissionController {

    var checkCount: Int = 0
        private set

    var requestCount: Int = 0
        private set

    /** Every permission [openSettings] was called for. */
    val openedSettings: MutableList<Permission> = mutableListOf()

    /** What [openSettings] reports. */
    var settingsAvailable: Boolean = true

    /** Runs inside [request], before it resolves — a seam for holding the "dialog" open. */
    var whileRequesting: (suspend () -> Unit)? = null

    /** Runs inside [check] after it read the status and before it answers — a slow platform read. */
    var whileChecking: (suspend () -> Unit)? = null

    /** What [availability] answers. */
    var availability: PermissionAvailability = PermissionAvailability.Available

    /** What [mayPromptWhenPermanentlyDenied] answers; `true` is an Android runtime dialog permission. */
    var mayPrompt: Boolean = false

    override fun mayPromptWhenPermanentlyDenied(permission: Permission): Boolean = mayPrompt

    /** What [requestSurface] answers; `null` is the interface default. */
    var surface: RequestSurface? = null

    /** Runs inside [availability] after it read the value and before it answers. */
    var whileReadingAvailability: (suspend () -> Unit)? = null

    /** Every service [openServiceSettings] was called for. */
    val openedServiceSettings: MutableList<DeviceService> = mutableListOf()

    /** What [openServiceSettings] reports. */
    var serviceSettingsAvailable: Boolean = true

    override suspend fun availability(permission: Permission): PermissionAvailability {
        val answer: PermissionAvailability = availability
        whileReadingAvailability?.invoke()
        return answer
    }

    override fun requestSurface(permission: Permission, status: PermissionStatus): RequestSurface =
        surface ?: super.requestSurface(permission, status)

    override fun openServiceSettings(service: DeviceService): Boolean {
        openedServiceSettings += service
        return serviceSettingsAvailable
    }

    override suspend fun check(permission: Permission): PermissionStatus {
        checkCount++
        val answer: PermissionStatus = status
        whileChecking?.invoke()
        return answer
    }

    override suspend fun request(permission: Permission): PermissionStatus {
        requestCount++
        whileRequesting?.invoke()
        status = requestOutcome
        return requestOutcome
    }

    override suspend fun request(permissions: Collection<Permission>): Map<Permission, PermissionStatus> =
        permissions.associateWith { permission -> request(permission) }

    override fun observe(permission: Permission): Flow<PermissionStatus> = flow { emit(check(permission)) }

    override fun openSettings(permission: Permission): Boolean {
        openedSettings += permission
        return settingsAvailable
    }
}
