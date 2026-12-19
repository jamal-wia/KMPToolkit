@file:OptIn(ExperimentalForeignApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.permission

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.logging.NoopLogger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.ExperimentalForeignApi

/** `requestSurface` of the iOS controller: it promises a dialog exactly where `request` asks iOS for one. */
class IosRequestSurfaceTest {

    private val entries: List<Permission> = CommonPermission.entries + IosPermission.Tracking +
        IosPermission.SpeechRecognition + IosPermission.Reminders + IosPermission.FocusStatus

    private val statuses: List<PermissionStatus> = listOf(
        PermissionStatus.NotDetermined, PermissionStatus.Denied(explainFirst = true),
        PermissionStatus.Denied(explainFirst = false), PermissionStatus.Granted, PermissionStatus.Limited,
        PermissionStatus.PermanentlyDenied, PermissionStatus.Restricted, PermissionStatus.Unavailable,
    )

    private fun controller(
        options: IosPermissionOptions = IosPermissionOptions(),
        port: FakeIosAuthorizationPort = FakeIosAuthorizationPort(),
    ): PermissionController = IosPermissionController(NoopLogger, options, { true }, port)

    private fun assertSurfaces(controller: PermissionController, fromLimited: Set<Permission>) {
        entries.forEach { permission: Permission ->
            statuses.forEach { status: PermissionStatus ->
                val asks: Boolean = status == PermissionStatus.NotDetermined || status is PermissionStatus.Denied ||
                    (status == PermissionStatus.Limited && permission in fromLimited)
                val expected: RequestSurface = if (asks) RequestSurface.SystemDialog else RequestSurface.None
                assertEquals(expected, controller.requestSurface(permission, status), "$permission from $status")
            }
        }
    }

    @Test
    fun `a dialog shows from undecided and denied and from a limited grant iOS can widen`() {
        assertSurfaces(controller(), setOf(CommonPermission.Notifications, CommonPermission.Calendar))
    }

    @Test
    fun `a configured temporary accuracy key widens approximate location too`() {
        val port = FakeIosAuthorizationPort().apply { temporaryPurposeKeys = setOf("Precise") }
        assertSurfaces(
            controller(IosPermissionOptions(temporaryFullAccuracyPurposeKey = "Precise"), port),
            setOf(CommonPermission.Notifications, CommonPermission.Calendar, CommonPermission.Location),
        )
    }

    @Test
    fun `provisional-only notifications have nothing more to ask for`() {
        assertSurfaces(
            controller(IosPermissionOptions(notificationOptions = setOf(IosNotificationOption.Provisional))),
            setOf(CommonPermission.Calendar),
        )
    }

    @Test
    fun `motion activity shows nothing without the hardware`() {
        val controller: PermissionController = controller(port = FakeIosAuthorizationPort().apply { motionAvailable = false })
        statuses.forEach { status: PermissionStatus ->
            assertEquals(RequestSurface.None, controller.requestSurface(CommonPermission.MotionActivity, status), "$status")
        }
    }

    @Test
    fun `a type the controller does not know shows nothing`() {
        val unknown: Permission = object : Permission {
            override val id: String = "UNKNOWN"
        }
        statuses.forEach { status: PermissionStatus ->
            assertEquals(RequestSurface.None, controller().requestSurface(unknown, status), "$status")
        }
    }
}
