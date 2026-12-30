package io.github.jamal_wia.kmptoolkit.permission

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.storage.testing.InMemoryKeyValueStorage
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** What [AndroidPermissionController.requestSurface] says a request would put on screen. */
@RunWith(AndroidJUnit4::class)
class AndroidRequestSurfaceTest {

    private val application: Application = ApplicationProvider.getApplicationContext()

    private val prompting: List<PermissionStatus> = listOf(
        PermissionStatus.NotDetermined,
        PermissionStatus.Denied(explainFirst = true),
        PermissionStatus.Denied(explainFirst = false),
        PermissionStatus.Limited,
    )

    private val silent: List<PermissionStatus> = listOf(
        PermissionStatus.Granted,
        PermissionStatus.PermanentlyDenied,
        PermissionStatus.Restricted,
        PermissionStatus.Unavailable,
    )

    private val screens: List<Permission> = AndroidPermission.specialAccesses + listOf(
        AndroidPermission.AccessibilityService(ComponentName("app", "Service")),
        AndroidPermission.DeviceAdmin(ComponentName("app", "Receiver")),
    )

    private val entries: List<Permission> = CommonPermission.entries + screens + listOf(
        AndroidPermission.NearbyWifiDevices,
        AndroidPermission.LocalNetwork,
        AndroidPermission.BodySensors,
        AndroidPermission.BodySensorsBackground,
        AndroidPermission.Role.Home,
        AndroidPermission.Runtime("android.permission.READ_PHONE_STATE"),
    )

    private fun controller(sdk: Int, targetSdk: Int = sdk): AndroidPermissionController =
        testController(application, InMemoryKeyValueStorage(), sdkInt = sdk, targetSdk = targetSdk)

    /** Runtime entries Android answers on a Settings screen on [sdk], for an app targeting [sdk]. */
    private fun redirected(sdk: Int): Set<Permission> = buildSet {
        if (sdk >= Build.VERSION_CODES.R) add(CommonPermission.LocationBackground)
        if (sdk >= Build.VERSION_CODES.TIRAMISU) add(AndroidPermission.BodySensorsBackground)
        // Health Connect from API 36.
        if (sdk >= Build.VERSION_CODES.BAKLAVA) add(AndroidPermission.BodySensors)
    }

    /** Entries with no runtime dialog on [sdk]: the capability needs no grant there. */
    private fun withoutDialog(sdk: Int): Set<Permission> = buildSet {
        add(AndroidPermission.LocalNetwork) // a dialog only for an app targeting API 37, on API 37
        add(CommonPermission.Nfc) // install-time, never asked
        if (sdk >= Build.VERSION_CODES.Q) add(CommonPermission.PhotoLibraryAdd) else add(CommonPermission.MotionActivity)
        if (sdk < Build.VERSION_CODES.S) {
            add(CommonPermission.BluetoothConnect)
            add(CommonPermission.BluetoothAdvertise)
        }
        if (sdk < Build.VERSION_CODES.TIRAMISU) add(CommonPermission.Notifications)
    }

    @Test
    fun `every entry against every status with the foreground permissions granted`() {
        shadowOf(application).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.BODY_SENSORS,
            "android.permission.health.READ_HEART_RATE",
        )
        val levels: List<Int> = listOf(
            Build.VERSION_CODES.Q,
            Build.VERSION_CODES.R,
            Build.VERSION_CODES.TIRAMISU,
            Build.VERSION_CODES.BAKLAVA,
        )
        for (sdk in levels) {
            val controller: AndroidPermissionController = controller(sdk)
            for (entry in entries) {
                for (status in silent) {
                    assertEquals(RequestSurface.None, controller.requestSurface(entry, status), "$entry $status API $sdk")
                }
                val expected: RequestSurface = when {
                    entry in screens || entry in redirected(sdk) -> RequestSurface.SystemScreen
                    entry in withoutDialog(sdk) -> RequestSurface.None
                    else -> RequestSurface.SystemDialog
                }
                for (status in prompting) {
                    assertEquals(expected, controller.requestSurface(entry, status), "$entry $status API $sdk")
                }
            }
        }
    }

    @Test
    fun `background location is a dialog on API 29 and a screen from API 30`() {
        shadowOf(application).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        val raw = AndroidPermission.Runtime(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        for (entry in listOf(CommonPermission.LocationBackground, raw)) {
            assertEquals(
                RequestSurface.SystemDialog,
                controller(Build.VERSION_CODES.Q).requestSurface(entry, PermissionStatus.NotDetermined),
                "$entry",
            )
            assertEquals(
                RequestSurface.SystemScreen,
                controller(Build.VERSION_CODES.R).requestSurface(entry, PermissionStatus.NotDetermined),
                "$entry",
            )
        }
    }

    @Test
    fun `an app targeting below API 30 gets a dialog for background permissions`() {
        shadowOf(application).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.BODY_SENSORS,
        )
        val controller: AndroidPermissionController =
            controller(Build.VERSION_CODES.TIRAMISU, targetSdk = Build.VERSION_CODES.Q)
        for (entry in listOf(CommonPermission.LocationBackground, AndroidPermission.BodySensorsBackground)) {
            assertEquals(
                RequestSurface.SystemDialog,
                controller.requestSurface(entry, PermissionStatus.NotDetermined),
                "$entry",
            )
        }
    }

    @Test
    fun `an app targeting below API 33 cannot ask for notifications on API 33`() {
        val controller: AndroidPermissionController =
            controller(Build.VERSION_CODES.TIRAMISU, targetSdk = Build.VERSION_CODES.S_V2)
        val raw = AndroidPermission.Runtime(Manifest.permission.POST_NOTIFICATIONS)
        for (entry in listOf(CommonPermission.Notifications, raw)) {
            assertEquals(
                RequestSurface.None,
                controller.requestSurface(entry, PermissionStatus.NotDetermined),
                "$entry",
            )
        }
    }

    @Test
    fun `local network is a dialog for an app targeting API 37 on API 37`() {
        assertEquals(
            RequestSurface.SystemDialog,
            controller(Build.VERSION_CODES.CINNAMON_BUN)
                .requestSurface(AndroidPermission.LocalNetwork, PermissionStatus.NotDetermined),
        )
    }

    @Test
    fun `a background permission asked by its raw name shows nothing without the foreground grant`() {
        val location = AndroidPermission.Runtime(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        val sensors = AndroidPermission.Runtime(Manifest.permission.BODY_SENSORS_BACKGROUND)
        val cases: List<Pair<Permission, Int>> = listOf(
            location to Build.VERSION_CODES.R,
            sensors to Build.VERSION_CODES.TIRAMISU,
        )
        shadowOf(application).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.BODY_SENSORS,
        )
        for ((entry, sdk) in cases) {
            assertEquals(
                RequestSurface.None,
                controller(sdk).requestSurface(entry, PermissionStatus.NotDetermined),
                "$entry API $sdk",
            )
        }
        shadowOf(application).grantPermissions(
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.BODY_SENSORS,
        )
        for ((entry, sdk) in cases) {
            assertEquals(
                RequestSurface.SystemScreen,
                controller(sdk).requestSurface(entry, PermissionStatus.NotDetermined),
                "$entry API $sdk",
            )
        }
    }

    @Test
    fun `below API 29 background location is foreground location`() {
        assertEquals(
            RequestSurface.SystemDialog,
            controller(Build.VERSION_CODES.P)
                .requestSurface(CommonPermission.LocationBackground, PermissionStatus.NotDetermined),
        )
    }

    @Test
    fun `a background permission without its foreground grant shows nothing`() {
        shadowOf(application).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.BODY_SENSORS,
        )
        // Body sensors have a background grant of their own only from API 33.
        val cases: List<Pair<Permission, Int>> = listOf(
            CommonPermission.LocationBackground to Build.VERSION_CODES.Q,
            CommonPermission.LocationBackground to Build.VERSION_CODES.TIRAMISU,
            AndroidPermission.BodySensorsBackground to Build.VERSION_CODES.TIRAMISU,
        )
        for ((entry, sdk) in cases) {
            assertEquals(
                RequestSurface.None,
                controller(sdk).requestSurface(entry, PermissionStatus.NotDetermined),
                "$entry API $sdk",
            )
        }
    }
}
