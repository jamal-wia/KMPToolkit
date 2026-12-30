package io.github.jamal_wia.kmptoolkit.permission

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.nfc.NfcAdapter
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.activity.ActivitySubscription
import io.github.jamal_wia.kmptoolkit.logging.LogLevel
import io.github.jamal_wia.kmptoolkit.logging.Logger
import io.github.jamal_wia.kmptoolkit.storage.KeyValueStorage
import io.github.jamal_wia.kmptoolkit.storage.StorageResult
import io.github.jamal_wia.kmptoolkit.storage.testing.InMemoryKeyValueStorage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNfcAdapter

/**
 * What [AndroidPermissionController.availability] reads: hardware and device services, per catalog
 * entry. It never shows UI, writes nothing and never throws.
 */
@RunWith(AndroidJUnit4::class)
class AndroidAvailabilityTest {

    private val application: Application = ApplicationProvider.getApplicationContext()

    private val features: List<String> = listOf(
        PackageManager.FEATURE_LOCATION,
        PackageManager.FEATURE_CAMERA_ANY,
        PackageManager.FEATURE_MICROPHONE,
        PackageManager.FEATURE_BLUETOOTH,
        PackageManager.FEATURE_BLUETOOTH_LE,
        PackageManager.FEATURE_NFC,
    )

    private val ownFeature: Map<Permission, String> = mapOf(
        CommonPermission.Location to PackageManager.FEATURE_LOCATION,
        CommonPermission.LocationBackground to PackageManager.FEATURE_LOCATION,
        CommonPermission.Camera to PackageManager.FEATURE_CAMERA_ANY,
        CommonPermission.Microphone to PackageManager.FEATURE_MICROPHONE,
        CommonPermission.BluetoothConnect to PackageManager.FEATURE_BLUETOOTH,
        CommonPermission.BluetoothScan to PackageManager.FEATURE_BLUETOOTH,
        CommonPermission.BluetoothAdvertise to PackageManager.FEATURE_BLUETOOTH_LE,
        CommonPermission.Nfc to PackageManager.FEATURE_NFC,
    )

    private val entries: List<Permission> = CommonPermission.entries + AndroidPermission.specialAccesses +
        listOf(
            AndroidPermission.NearbyWifiDevices,
            AndroidPermission.LocalNetwork,
            AndroidPermission.BodySensors,
            AndroidPermission.BodySensorsBackground,
            AndroidPermission.Role.Home,
            AndroidPermission.Runtime("android.permission.READ_PHONE_STATE"),
        )

    private val locationOff: PermissionAvailability =
        PermissionAvailability.ServiceDisabled(DeviceService.Location, canOpenSettings = true)

    private val bluetoothOff: PermissionAvailability =
        PermissionAvailability.ServiceDisabled(DeviceService.Bluetooth, canOpenSettings = true)

    private fun setFeatures(present: Set<String>) {
        // The NFC adapter is fetched while the feature is there, and switched on.
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_NFC, true)
        ShadowNfcAdapter.setNfcHardwareExists(true)
        shadowOf(NfcAdapter.getDefaultAdapter(application)).setEnabled(true)
        features.forEach { shadowOf(application.packageManager).setSystemFeature(it, it in present) }
    }

    private fun setLocation(on: Boolean) {
        val manager = application.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        shadowOf(manager).setLocationEnabled(on)
    }

    private fun setBluetooth(on: Boolean) {
        val adapter: BluetoothAdapter = (application.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setEnabled(on)
    }

    private fun expected(
        entry: Permission,
        sdk: Int,
        present: Set<String>,
        location: Boolean,
        bluetooth: Boolean,
    ): PermissionAvailability {
        if (entry == AndroidPermission.NearbyWifiDevices && !location &&
            sdk in Build.VERSION_CODES.P..Build.VERSION_CODES.S_V2
        ) {
            return locationOff
        }
        val feature: String = ownFeature[entry] ?: return PermissionAvailability.Available
        if (feature !in present) return PermissionAvailability.HardwareAbsent
        return when (entry) {
            CommonPermission.Location, CommonPermission.LocationBackground ->
                if (location) PermissionAvailability.Available else locationOff

            CommonPermission.Camera, CommonPermission.Microphone, CommonPermission.Nfc -> PermissionAvailability.Available
            else -> when {
                !bluetooth -> bluetoothOff
                entry == CommonPermission.BluetoothScan && sdk < Build.VERSION_CODES.S && !location -> locationOff
                else -> PermissionAvailability.Available
            }
        }
    }

    @Test
    fun `every entry against every feature and service state on API 30 and 31`() = runTest {
        val featureSets: List<Set<String>> =
            listOf(features.toSet(), emptySet<String>()) + features.map { features.toSet() - it }
        for (sdk in listOf(Build.VERSION_CODES.R, Build.VERSION_CODES.S)) {
            val controller: AndroidPermissionController = testController(application, InMemoryKeyValueStorage(), sdkInt = sdk)
            for (present in featureSets) for (location in listOf(true, false)) for (bluetooth in listOf(true, false)) {
                setFeatures(present)
                setLocation(location)
                setBluetooth(bluetooth)
                for (entry in entries) {
                    assertEquals(
                        expected(entry, sdk, present, location, bluetooth),
                        controller.availability(entry),
                        "$entry, API $sdk, features $present, location $location, Bluetooth $bluetooth",
                    )
                }
            }
        }
    }

    @Test
    fun `nearby Wi-Fi devices need the location service from API 28 to 32 only`() = runTest {
        setLocation(false)
        val expected: Map<Int, PermissionAvailability> = mapOf(
            Build.VERSION_CODES.O_MR1 to PermissionAvailability.Available,
            Build.VERSION_CODES.P to locationOff,
            Build.VERSION_CODES.S_V2 to locationOff,
            Build.VERSION_CODES.TIRAMISU to PermissionAvailability.Available,
        )
        for ((sdk, availability) in expected) {
            val controller: AndroidPermissionController = testController(application, InMemoryKeyValueStorage(), sdkInt = sdk)

            assertEquals(availability, controller.availability(AndroidPermission.NearbyWifiDevices), "API $sdk")
        }
    }

    private class CountingStorage(private val delegate: KeyValueStorage = InMemoryKeyValueStorage()) : KeyValueStorage by delegate {
        var calls: Int = 0
        override suspend fun get(key: String): StorageResult<String?> { calls++; return delegate.get(key) }
        override suspend fun put(key: String, value: String): StorageResult<Unit> { calls++; return delegate.put(key, value) }
        override suspend fun remove(key: String): StorageResult<Unit> { calls++; return delegate.remove(key) }
    }

    @Test
    fun `availability shows nothing and touches no flag`() = runTest {
        setFeatures(features.toSet())
        setLocation(false)
        setBluetooth(false)
        val storage = CountingStorage()
        val host = RecordingHost()
        var screens = 0
        val controller: AndroidPermissionController =
            testController(application, storage, host = host, launchScreen = { screens++; true })

        entries.forEach { controller.availability(it) }

        assertEquals(0, storage.calls)
        assertEquals(0, host.launchCount)
        assertEquals(emptyList(), host.intents)
        assertEquals(0, screens)
    }

    private class Warnings : Logger {
        val messages: MutableList<String> = mutableListOf()
        override val tag: String = "Warnings"
        override fun isLoggable(level: LogLevel): Boolean = true
        override fun log(level: LogLevel, throwable: Throwable?, message: () -> String) {
            if (level == LogLevel.WARN) messages += message()
        }
    }

    private fun throwingController(
        logger: Logger,
        features: (String) -> Boolean = { true },
        location: () -> Boolean = { true },
        bluetooth: () -> RadioState? = { RadioState.On },
    ): AndroidPermissionController = AndroidPermissionController(
        context = application,
        host = RecordingHost(),
        storage = InMemoryKeyValueStorage(),
        keyPrefix = "test",
        logger = logger,
        sdkInt = Build.VERSION_CODES.R,
        targetSdk = Build.VERSION_CODES.R,
        protectionOf = { Protection.Dangerous },
        shouldShowRationale = { false },
        awaitActivity = {},
        awaitLaunchable = { true },
        addResumedListener = {
            object : ActivitySubscription {
                override fun cancel() = Unit
            }
        },
        launchScreen = { true },
        disavowsLocationForScan = { true },
        declaredPermissions = { null },
        isRevokedByPolicy = { false },
        notificationsEnabled = { true },
        specialAccesses = SpecialAccesses(application, logger) { null },
        resultGrants = ResultGrants(application, logger),
        hasSystemFeature = features,
        locationEnabled = location,
        bluetoothState = bluetooth,
    )

    @Test
    fun `a Bluetooth read refused for a missing permission reads Available and is logged once`() = runTest {
        val warnings = Warnings()
        val controller: AndroidPermissionController = throwingController(warnings, bluetooth = { throw SecurityException("BLUETOOTH") })

        repeat(3) {
            assertEquals(PermissionAvailability.Available, controller.availability(CommonPermission.BluetoothConnect))
        }

        assertEquals(1, warnings.messages.size, "${warnings.messages}")
    }

    @Test
    fun `a throwing feature or location read reads Available and is logged once each`() = runTest {
        val warnings = Warnings()
        val controller: AndroidPermissionController = throwingController(
            warnings,
            features = { error("package manager died") },
            location = { error("location manager died") },
        )

        repeat(3) {
            assertEquals(PermissionAvailability.Available, controller.availability(CommonPermission.Location))
        }

        assertEquals(2, warnings.messages.size, "${warnings.messages}")
    }

    @Test
    fun `no Bluetooth adapter is absent hardware`() = runTest {
        val controller: AndroidPermissionController = throwingController(Warnings(), bluetooth = { null })
        val entries: List<Permission> =
            listOf(CommonPermission.BluetoothConnect, CommonPermission.BluetoothScan, CommonPermission.BluetoothAdvertise)

        for (entry in entries) {
            assertEquals(PermissionAvailability.HardwareAbsent, controller.availability(entry), "$entry")
        }
    }
}
