@file:OptIn(ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.permission

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.logging.NoopLogger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import platform.CoreBluetooth.CBManagerAuthorizationAllowedAlways
import platform.CoreBluetooth.CBManagerAuthorizationDenied
import platform.CoreBluetooth.CBManagerAuthorizationNotDetermined
import platform.CoreBluetooth.CBManagerAuthorizationRestricted
import platform.CoreBluetooth.CBManagerState
import platform.CoreBluetooth.CBManagerStatePoweredOff
import platform.CoreBluetooth.CBManagerStatePoweredOn
import platform.CoreBluetooth.CBManagerStateResetting
import platform.CoreBluetooth.CBManagerStateUnauthorized
import platform.CoreBluetooth.CBManagerStateUnknown
import platform.CoreBluetooth.CBManagerStateUnsupported
import platform.UIKit.UIApplicationOpenSettingsURLString

/** `availability` and `openServiceSettings` of the iOS controller, and the wait for the Bluetooth radio's state. */
class IosAvailabilityTest {

    private val bluetooth: List<Permission> = listOf(
        CommonPermission.BluetoothConnect, CommonPermission.BluetoothScan, CommonPermission.BluetoothAdvertise,
    )

    private val location: List<Permission> = listOf(CommonPermission.Location, CommonPermission.LocationBackground)

    private fun controller(port: FakeIosAuthorizationPort, hasKey: Boolean = true): PermissionController =
        IosPermissionController(NoopLogger, IosPermissionOptions(), { hasKey }, port)

    private suspend fun PermissionController.every(): Map<Permission, PermissionAvailability> =
        (CommonPermission.entries + IosPermission.Tracking + IosPermission.SpeechRecognition +
            IosPermission.Reminders + IosPermission.FocusStatus).associateWith { availability(it) }

    private fun unavailable(all: Map<Permission, PermissionAvailability>): Map<Permission, PermissionAvailability> =
        all.filterValues { it != PermissionAvailability.Available }

    @Test
    fun `with every service on and all hardware present everything is available`() = runTest {
        val port = FakeIosAuthorizationPort().apply { bluetooth = CBManagerAuthorizationAllowedAlways }
        assertEquals(emptyMap(), unavailable(controller(port).every()))
    }

    @Test
    fun `location services switched off disable both location entries and nothing else`() = runTest {
        val port = FakeIosAuthorizationPort().apply { locationServicesOn = false }
        val off = PermissionAvailability.ServiceDisabled(DeviceService.Location, canOpenSettings = true)
        assertEquals(location.associateWith<Permission, PermissionAvailability> { off }, unavailable(controller(port).every()))
    }

    @Test
    fun `each missing piece of hardware is reported on its own entry only`() = runTest {
        val cases: List<Pair<Permission, FakeIosAuthorizationPort.() -> Unit>> = listOf(
            CommonPermission.Camera to { videoCaptureDevice = false },
            CommonPermission.Microphone to { audioInput = false },
            CommonPermission.MotionActivity to { motionAvailable = false },
        )
        cases.forEach { (permission: Permission, script: FakeIosAuthorizationPort.() -> Unit) ->
            val port = FakeIosAuthorizationPort().apply(script)
            assertEquals(
                mapOf<Permission, PermissionAvailability>(permission to PermissionAvailability.HardwareAbsent),
                unavailable(controller(port).every()),
                "$permission",
            )
        }
    }

    @Test
    fun `the radio state maps to a disabled service or missing hardware and anything else to available`() = runTest {
        val off = PermissionAvailability.ServiceDisabled(DeviceService.Bluetooth, canOpenSettings = false)
        val cases: List<Pair<CBManagerState?, PermissionAvailability>> = listOf(
            CBManagerStatePoweredOn to PermissionAvailability.Available,
            CBManagerStatePoweredOff to off,
            CBManagerStateUnsupported to PermissionAvailability.HardwareAbsent,
            CBManagerStateResetting to PermissionAvailability.Available,
            CBManagerStateUnauthorized to PermissionAvailability.Available,
            null to PermissionAvailability.Available,
        )
        cases.forEach { (state: CBManagerState?, expected: PermissionAvailability) ->
            val port = FakeIosAuthorizationPort().apply {
                bluetooth = CBManagerAuthorizationAllowedAlways
                bluetoothPower = state
            }
            this@IosAvailabilityTest.bluetooth.forEach { permission: Permission ->
                assertEquals(expected, controller(port).availability(permission), "$permission in state $state")
            }
        }
    }

    @Test
    fun `without the Bluetooth authorization or its purpose string no manager is created`() = runTest {
        val unauthorized = listOf(
            CBManagerAuthorizationNotDetermined, CBManagerAuthorizationDenied, CBManagerAuthorizationRestricted,
        )
        bluetooth.forEach { permission: Permission ->
            unauthorized.forEach { authorization ->
                val port = FakeIosAuthorizationPort().apply {
                    this.bluetooth = authorization
                    bluetoothPower = CBManagerStatePoweredOff
                }
                assertEquals(PermissionAvailability.Available, controller(port).availability(permission))
                assertEquals(0, port.count("bluetoothPowerState"), "$permission under $authorization")
            }
            val keyless = FakeIosAuthorizationPort().apply { this.bluetooth = CBManagerAuthorizationAllowedAlways }
            assertEquals(PermissionAvailability.Available, controller(keyless, hasKey = false).availability(permission))
            assertEquals(0, keyless.count("bluetoothPowerState"), "$permission without a purpose string")
        }
    }

    @Test
    fun `an availability read raises no request and opens nothing`() = runTest {
        val port = FakeIosAuthorizationPort().apply { bluetooth = CBManagerAuthorizationAllowedAlways }
        controller(port).every()
        assertEquals(emptyList(), port.calls.filter { it.startsWith("request") || it == "openSettingsUrl" })
    }

    @Test
    fun `only the location service has a settings page`() {
        val port = FakeIosAuthorizationPort()
        val controller: PermissionController = controller(port)

        assertFalse(controller.openServiceSettings(DeviceService.Bluetooth))
        assertEquals(emptyList(), port.openedUrls)
        assertTrue(controller.openServiceSettings(DeviceService.Location))
        assertEquals(listOf(UIApplicationOpenSettingsURLString), port.openedUrls)

        port.canOpenUrl = false
        assertFalse(controller.openServiceSettings(DeviceService.Location))
    }

    // --- the wait for the radio's first state, on virtual time ---------------------------------------

    private class Radio {
        var report: ((CBManagerState) -> Unit)? = null
        var released: Int = 0

        fun open(onState: (CBManagerState) -> Unit): () -> Unit {
            report = onState
            return { released++ }
        }
    }

    @Test
    fun `the first state other than unknown answers and releases the manager once`() = runTest {
        val radio = Radio()
        val answer: Deferred<CBManagerState?> = async { BluetoothPower.awaitFirstState(radio::open) }
        runCurrent()

        radio.report?.invoke(CBManagerStateUnknown)
        runCurrent()
        assertFalse(answer.isCompleted)
        assertEquals(0, radio.released)

        radio.report?.invoke(CBManagerStatePoweredOff)
        radio.report?.invoke(CBManagerStatePoweredOn)
        assertEquals(CBManagerStatePoweredOff, answer.await())
        assertEquals(1, radio.released)
    }

    @Test
    fun `a state delivered while the manager is still being opened answers`() = runTest {
        var released = 0
        val answer: CBManagerState? = BluetoothPower.awaitFirstState { onState ->
            onState(CBManagerStatePoweredOn)
            val release: () -> Unit = { released++ }
            release
        }
        assertEquals(CBManagerStatePoweredOn, answer)
        assertEquals(1, released)
    }

    @Test
    fun `a radio that never answers is given up on after a second and released`() = runTest {
        val radio = Radio()
        val answer: Deferred<CBManagerState?> = async { BluetoothPower.awaitFirstState(radio::open) }
        advanceTimeBy(999)
        runCurrent()
        assertFalse(answer.isCompleted)

        assertNull(answer.await())
        assertEquals(1_000, currentTime)
        assertEquals(1, radio.released)
        radio.report?.invoke(CBManagerStatePoweredOn)
    }

    @Test
    fun `a caller cancelled mid wait releases the manager and a late state is ignored`() = runTest {
        val radio = Radio()
        val answer: Deferred<CBManagerState?> = async { BluetoothPower.awaitFirstState(radio::open) }
        runCurrent()

        answer.cancel()
        runCurrent()
        assertTrue(answer.isCancelled)
        assertEquals(1, radio.released)
        radio.report?.invoke(CBManagerStatePoweredOn)
    }

    @Test
    fun `a cancelled availability read leaves the controller usable`() = runTest {
        val port = FakeIosAuthorizationPort().apply {
            bluetooth = CBManagerAuthorizationAllowedAlways
            gates["bluetoothPowerState"] = CompletableDeferred()
        }
        val controller: PermissionController = controller(port)
        val read: Deferred<PermissionAvailability> = async { controller.availability(CommonPermission.BluetoothScan) }
        runCurrent()
        read.cancel()
        runCurrent()

        port.gates.clear()
        assertEquals(PermissionAvailability.Available, controller.availability(CommonPermission.BluetoothScan))
    }
}
