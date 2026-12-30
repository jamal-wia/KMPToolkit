@file:OptIn(ExperimentalForeignApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.permission

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSBundle
import platform.Foundation.NSProcessInfo
import platform.UIKit.UIApplicationOpenSettingsURLString
import platform.UserNotifications.UNAuthorizationStatusAuthorized
import platform.UserNotifications.UNAuthorizationStatusDenied
import platform.UserNotifications.UNAuthorizationStatusNotDetermined

/** `CommonPermission.NotificationChannel` and `CommonPermission.Nfc` on iOS. */
class IosChannelAndNfcTest {

    private val orders: Permission = CommonPermission.NotificationChannel("orders")
    private val nfc: Permission = CommonPermission.Nfc
    private val logger = ListLogger()

    private fun controller(port: FakeIosAuthorizationPort, hasKey: Boolean = true): PermissionController =
        IosPermissionController(logger, IosPermissionOptions(), { hasKey }, port)

    @Test
    fun `a channel value is Notifications in status surface request and settings`() = runTest {
        val port = FakeIosAuthorizationPort()
        val controller: PermissionController = controller(port, hasKey = false)
        listOf(
            UNAuthorizationStatusNotDetermined,
            UNAuthorizationStatusDenied,
            UNAuthorizationStatusAuthorized,
        ).forEach {
            port.notification = it
            val status: PermissionStatus = controller.check(CommonPermission.Notifications)
            assertEquals(status, controller.check(orders))
            assertEquals(
                controller.requestSurface(CommonPermission.Notifications, status),
                controller.requestSurface(orders, status),
            )
            assertEquals(PermissionAvailability.Available, controller.availability(orders))
        }

        port.notification = UNAuthorizationStatusNotDetermined
        port.hooks["requestNotifications"] = { port.notification = UNAuthorizationStatusAuthorized }
        assertEquals(PermissionStatus.Granted, controller.request(orders))
        assertEquals(1, port.count("requestNotifications"))

        assertTrue(controller.openSettings(CommonPermission.Notifications))
        assertTrue(controller.openSettings(orders))
        assertEquals(port.openedUrls[0], port.openedUrls[1])
    }

    @Test
    fun `NFC is granted with its purpose string and never asks`() = runTest {
        val port = FakeIosAuthorizationPort()

        assertEquals(PermissionStatus.Granted, controller(port).check(nfc))
        assertEquals(PermissionStatus.Granted, controller(port).request(nfc))
        assertEquals(RequestSurface.None, controller(port).requestSurface(nfc, PermissionStatus.NotDetermined))
        assertEquals(PermissionStatus.Unavailable, controller(port, hasKey = false).check(nfc))
        assertTrue(port.calls.none { it.startsWith("request") }, "${port.calls}")
        assertTrue(controller(port).openSettings(nfc))
        assertEquals(listOf(UIApplicationOpenSettingsURLString), port.openedUrls)
    }

    @Test
    fun `NFC availability is the reader and an unreadable answer is available and logged once`() = runTest {
        val port = FakeIosAuthorizationPort()
        val controller: PermissionController = controller(port)

        assertEquals(PermissionAvailability.Available, controller.availability(nfc))
        port.nfcReading = false
        assertEquals(PermissionAvailability.HardwareAbsent, controller.availability(nfc))
        port.nfcReading = null
        repeat(3) { assertEquals(PermissionAvailability.Available, controller.availability(nfc)) }
        assertEquals(1, logger.messages.size, "${logger.messages}")
    }

    @Test
    fun `the class property is read by name and an unknown one answers null`() {
        assertEquals(true, NfcReader.classFlag("NSThread", "isMainThread") != null)
        assertNull(NfcReader.classFlag("NSThread", "noSuchFlag"))
        assertNull(NfcReader.classFlag("NoSuchClass", "readingAvailable"))
    }

    @Test
    fun `the real read finds no reader on a Simulator`() {
        assertEquals(false, NfcReader.isReadingAvailable())
    }

    /** A Simulator process does not find the framework by its device path, so it is loaded from the runtime root. */
    @Test
    fun `the class property of the real reader session reads false on a Simulator`() {
        val root: String = assertNotNull(NSProcessInfo.processInfo.environment["IPHONE_SIMULATOR_ROOT"] as? String)
        val framework: NSBundle =
            assertNotNull(NSBundle.bundleWithPath("$root/System/Library/Frameworks/CoreNFC.framework"))
        assertTrue(framework.load())

        assertEquals(false, NfcReader.classFlag("NFCReaderSession", "readingAvailable"))
    }
}
