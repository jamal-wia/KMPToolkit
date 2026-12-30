@file:OptIn(ExperimentalForeignApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.permission

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.logging.NoopLogger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import kotlinx.coroutines.test.runTest
import platform.Speech.SFSpeechRecognizerAuthorizationStatus

/** `requestSurface` of the iOS controller: it promises a dialog exactly where `request` asks iOS for one. */
class IosRequestSurfaceTest {

    private val entries: List<Permission> = CommonPermission.entries + IosPermission.Tracking +
        IosPermission.SpeechRecognition + IosPermission.Reminders + IosPermission.FocusStatus + IosPermission.Alarms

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
                // NFC has no prompt at all.
                val asks: Boolean = permission != CommonPermission.Nfc &&
                    (status == PermissionStatus.NotDetermined || status is PermissionStatus.Denied ||
                        (status == PermissionStatus.Limited && permission in fromLimited))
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
    fun `from every platform state the surface is a dialog exactly when request asks the platform`() = runTest {
        val accuracy = IosPermissionOptions(temporaryFullAccuracyPurposeKey = "Precise")
        val provisional = IosPermissionOptions(notificationOptions = setOf(IosNotificationOption.Provisional))
        val variants: List<IosPermissionOptions> = listOf(IosPermissionOptions(), accuracy, provisional)
        var dialogs = 0
        variants.forEach { options: IosPermissionOptions ->
            for (raw in 0..5) {
                listOf(false, true).forEach { flag: Boolean ->
                    entries.forEach { permission: Permission ->
                        val port = FakeIosAuthorizationPort().apply { script(raw, flag) }
                        val controller: PermissionController = controller(options, port)
                        val status: PermissionStatus = controller.check(permission)
                        val surface: RequestSurface = controller.requestSurface(permission, status)

                        controller.request(permission)

                        val asked: Boolean = port.calls.any { it.startsWith("request") }
                        assertEquals(
                            asked,
                            surface == RequestSurface.SystemDialog,
                            "$permission from $status, raw $raw, flag $flag, $options: ${port.calls}",
                        )
                        if (asked) dialogs++
                    }
                }
            }
        }
        assertTrue(dialogs > 0)
    }

    /** Every authorization set to the raw value [raw]; [flag] turns on reduced accuracy and the rarer branches. */
    private fun FakeIosAuthorizationPort.script(raw: Int, flag: Boolean) {
        temporaryPurposeKeys = setOf("Precise")
        temporaryFullAccuracyAccepted = false
        locationReduced = flag
        alwaysUpgradeAsked = flag
        motionAvailable = !flag
        notification = raw.convert()
        recordState = raw.convert()
        camera = raw.convert()
        location = raw.convert()
        mediaLibrary = raw.convert()
        bluetooth = raw.convert()
        photoReadWrite = raw.convert()
        photoAddOnly = raw.convert()
        contacts = raw.convert()
        calendar = raw.convert()
        reminders = raw.convert()
        motion = raw.convert()
        tracking = raw.convert()
        speech = SFSpeechRecognizerAuthorizationStatus.entries.firstOrNull { it.value.toInt() == raw }
            ?: SFSpeechRecognizerAuthorizationStatus.SFSpeechRecognizerAuthorizationStatusNotDetermined
        focus = raw.convert()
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
