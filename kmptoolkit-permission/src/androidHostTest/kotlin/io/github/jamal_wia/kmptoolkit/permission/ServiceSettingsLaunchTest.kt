package io.github.jamal_wia.kmptoolkit.permission

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.activity.SystemScreenRequest
import io.github.jamal_wia.kmptoolkit.storage.testing.InMemoryKeyValueStorage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith

/** What [AndroidPermissionController.openServiceSettings] hands the `SystemScreenLauncher`. */
@RunWith(AndroidJUnit4::class)
class ServiceSettingsLaunchTest {

    private val application: Application = ApplicationProvider.getApplicationContext()

    private fun controller(launch: (SystemScreenRequest) -> Boolean): AndroidPermissionController =
        testController(application, InMemoryKeyValueStorage(), launchScreen = launch)

    private fun requestFor(service: DeviceService): SystemScreenRequest {
        val requests: MutableList<SystemScreenRequest> = mutableListOf()
        assertTrue(controller { requests += it; true }.openServiceSettings(service))
        return requests.single()
    }

    @Test
    fun `location opens the location settings`() {
        val request: SystemScreenRequest = requestFor(DeviceService.Location)

        assertEquals(ServiceSettingsScreen(DeviceService.Location), request.kind)
        assertEquals(listOf<String?>(Settings.ACTION_LOCATION_SOURCE_SETTINGS), request.candidates.map { it.action })
    }

    @Test
    fun `Bluetooth offers the in-place prompt first and the settings screen second`() {
        val request: SystemScreenRequest = requestFor(DeviceService.Bluetooth)

        assertEquals(ServiceSettingsScreen(DeviceService.Bluetooth), request.kind)
        assertEquals(
            listOf<String?>(BluetoothAdapter.ACTION_REQUEST_ENABLE, Settings.ACTION_BLUETOOTH_SETTINGS),
            request.candidates.map { it.action },
        )
    }

    @Test
    fun `the Bluetooth settings open when the prompt is refused for a missing permission`() {
        val started: MutableList<String?> = mutableListOf()
        val opened: Boolean = controller { request ->
            request.startFirstResolvable { intent: Intent ->
                if (intent.action == BluetoothAdapter.ACTION_REQUEST_ENABLE) throw SecurityException("BLUETOOTH_CONNECT")
                started += intent.action
            }
        }.openServiceSettings(DeviceService.Bluetooth)

        assertTrue(opened)
        assertEquals(listOf<String?>(Settings.ACTION_BLUETOOTH_SETTINGS), started)
    }

    @Test
    fun `false when nothing resolves`() {
        for (service in DeviceService.entries) {
            val controller: AndroidPermissionController = controller { request ->
                request.startFirstResolvable { throw ActivityNotFoundException() }
            }
            assertFalse(controller.openServiceSettings(service), "$service")
        }
    }

    @Test
    fun `false when the launcher throws`() {
        assertFalse(controller { error("launcher") }.openServiceSettings(DeviceService.Location))
    }
}
