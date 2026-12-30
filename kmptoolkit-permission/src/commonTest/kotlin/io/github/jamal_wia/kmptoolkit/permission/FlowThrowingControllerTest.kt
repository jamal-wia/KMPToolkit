package io.github.jamal_wia.kmptoolkit.permission

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest

/**
 * `PermissionRequestFlow` documents that it never stays `Requesting` forever ("Left at Requesting, every
 * method would refuse to move the flow for the life of its holder"). A controller that throws from
 * `request` (a custom implementation of the public interface) must not strand it there either.
 */
class FlowThrowingControllerTest {

    private class ThrowingController(
        private val status: PermissionStatus,
        private val surface: RequestSurface = RequestSurface.SystemDialog,
    ) : PermissionController {
        var requests: Int = 0
        var availabilityFails: Boolean = false
        override suspend fun availability(permission: Permission): PermissionAvailability {
            if (availabilityFails) throw IllegalStateException("the platform failed")
            return PermissionAvailability.Available
        }
        override fun requestSurface(permission: Permission, status: PermissionStatus): RequestSurface = surface
        override suspend fun check(permission: Permission): PermissionStatus = status
        override suspend fun request(permission: Permission): PermissionStatus {
            requests++
            if (requests == 1) throw IllegalStateException("the platform failed")
            return PermissionStatus.Granted
        }
        override suspend fun request(permissions: Collection<Permission>): Map<Permission, PermissionStatus> = emptyMap()
        override fun observe(permission: Permission): Flow<PermissionStatus> = emptyFlow()
        override fun openSettings(permission: Permission): Boolean = false
    }

    @Test
    fun `a request that throws does not leave the flow requesting for good`() = runTest {
        val flow = PermissionRequestFlow(CommonPermission.Camera, ThrowingController(PermissionStatus.NotDetermined))

        assertFailsWith<IllegalStateException> { flow.start() }

        assertEquals(PermissionFlowState.Idle, flow.state.value, "the flow is stuck on Requesting after the failure")
        // and it is usable again
        assertEquals(PermissionFlowState.Granted, flow.start())
    }

    @Test
    fun `an accepted explanation whose request throws does not leave the flow requesting for good`() = runTest {
        val flow = PermissionRequestFlow(CommonPermission.Camera, ThrowingController(PermissionStatus.Denied(explainFirst = true)))
        assertEquals(
            PermissionFlowState.AwaitingExplanation(ExplanationMoment.AfterRefusal, ExplanationNext.SystemDialog),
            flow.start(),
        )

        assertFailsWith<IllegalStateException> { flow.explanationAccepted() }

        assertEquals(PermissionFlowState.Idle, flow.state.value)
    }

    @Test
    fun `T13 a system screen request that throws stays a pending settings trip`() = runTest {
        val controller = ThrowingController(PermissionStatus.NotDetermined, RequestSurface.SystemScreen)
        val flow = PermissionRequestFlow(
            CommonPermission.Camera,
            controller,
            ExplanationPolicy(beforeSettingsScreen = false),
        )

        assertFailsWith<IllegalStateException> { flow.start() }

        assertEquals(
            PermissionFlowState.AwaitingReturnFromSettings(ExplanationMoment.BeforeSettingsScreen),
            flow.state.value,
        )
    }

    @Test
    fun `T30 a read that throws leaves the state unchanged`() = runTest {
        val controller = ThrowingController(PermissionStatus.Denied(explainFirst = true))
        val flow = PermissionRequestFlow(CommonPermission.Camera, controller)
        controller.availabilityFails = true

        assertFailsWith<IllegalStateException> { flow.start() }
        assertFailsWith<IllegalStateException> { flow.refresh() }
        assertEquals(PermissionFlowState.Idle, flow.state.value)

        controller.availabilityFails = false
        val asked: PermissionFlowState = flow.start()
        controller.availabilityFails = true

        assertFailsWith<IllegalStateException> { flow.explanationAccepted() }
        assertFailsWith<IllegalStateException> { flow.refresh() }
        assertEquals(asked, flow.state.value)
        assertEquals(0, controller.requests)
    }
}
