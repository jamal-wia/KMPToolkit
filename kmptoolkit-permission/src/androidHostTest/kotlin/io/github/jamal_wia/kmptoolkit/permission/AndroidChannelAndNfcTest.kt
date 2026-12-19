package io.github.jamal_wia.kmptoolkit.permission

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.os.Build
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.activity.ActivitySubscription
import io.github.jamal_wia.kmptoolkit.activity.SystemScreenRequest
import io.github.jamal_wia.kmptoolkit.logging.LogLevel
import io.github.jamal_wia.kmptoolkit.logging.Logger
import io.github.jamal_wia.kmptoolkit.storage.KeyValueStorage
import io.github.jamal_wia.kmptoolkit.storage.testing.InMemoryKeyValueStorage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNfcAdapter
import org.robolectric.util.ReflectionHelpers

/** `CommonPermission.NotificationChannel` and `CommonPermission.Nfc` on Android. */
@RunWith(AndroidJUnit4::class)
class AndroidChannelAndNfcTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val storage = InMemoryKeyValueStorage()
    private val warnings = Warnings()
    private val orders = CommonPermission.NotificationChannel("orders")

    private val channelOff = PermissionAvailability.NotificationChannelDisabled(groupBlocked = false)
    private val groupOff = PermissionAvailability.NotificationChannelDisabled(groupBlocked = true)
    private val nfcOff = PermissionAvailability.ServiceDisabled(DeviceService.Nfc, canOpenSettings = true)

    private class Warnings : Logger {
        val messages: MutableList<String> = mutableListOf()

        override val tag: String = "Warnings"
        override fun isLoggable(level: LogLevel): Boolean = true
        override fun log(level: LogLevel, throwable: Throwable?, message: () -> String) {
            if (level == LogLevel.WARN) messages += message()
        }
    }

    private fun controller(
        sdk: Int = Build.VERSION.SDK_INT,
        launched: MutableList<SystemScreenRequest> = mutableListOf(),
    ): AndroidPermissionController = testController(
        application,
        storage,
        sdkInt = sdk,
        launchScreen = { launched += it; true },
        logger = warnings,
    )

    private val manager: NotificationManager
        get() = application.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun createChannel(
        importance: Int = NotificationManager.IMPORTANCE_DEFAULT,
        group: String? = null,
    ) {
        val channel = NotificationChannel("orders", "Orders", importance)
        channel.group = group
        manager.createNotificationChannel(channel)
    }

    private fun createGroup(blocked: Boolean) {
        val group = NotificationChannelGroup("shop", "Shop")
        if (blocked) {
            ReflectionHelpers.callInstanceMethod<Any>(
                group,
                "setBlocked",
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true),
            )
        }
        manager.createNotificationChannelGroup(group)
    }

    private fun setNfc(feature: Boolean = true, enabled: Boolean = true) {
        // The adapter is fetched while the feature is there.
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_NFC, true)
        ShadowNfcAdapter.setNfcHardwareExists(true)
        shadowOf(NfcAdapter.getDefaultAdapter(application)).setEnabled(enabled)
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_NFC, feature)
    }

    private suspend fun channelStates(sdk: Int): List<PermissionAvailability> {
        val controller: AndroidPermissionController = controller(sdk)
        val states: MutableList<PermissionAvailability> = mutableListOf(controller.availability(orders))
        createChannel()
        states += controller.availability(orders)
        manager.deleteNotificationChannel("orders")
        createChannel(importance = NotificationManager.IMPORTANCE_NONE)
        states += controller.availability(orders)
        return states
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N_MR1])
    fun `API 25 has no channels`() = runTest {
        assertEquals(PermissionAvailability.Available, controller().availability(orders))
        assertTrue(warnings.messages.isEmpty(), "${warnings.messages}")
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O])
    fun `API 26 reads the channel's switch`() = runTest {
        assertEquals(
            listOf(PermissionAvailability.Available, PermissionAvailability.Available, channelOff),
            channelStates(Build.VERSION_CODES.O),
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O_MR1])
    fun `API 27 reads the channel and no group`() = runTest {
        createGroup(blocked = false)
        createChannel(group = "shop")

        assertEquals(PermissionAvailability.Available, controller().availability(orders))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    fun `API 28 reports a blocked group before the channel`() = runTest {
        createGroup(blocked = true)
        createChannel(importance = NotificationManager.IMPORTANCE_NONE, group = "shop")

        assertEquals(groupOff, controller().availability(orders))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    fun `API 33 reads every channel state`() = runTest {
        assertEquals(
            listOf(PermissionAvailability.Available, PermissionAvailability.Available, channelOff),
            channelStates(Build.VERSION_CODES.TIRAMISU),
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    fun `API 33 reads a channel in a group that is on`() = runTest {
        createGroup(blocked = false)
        createChannel(group = "shop")

        assertEquals(PermissionAvailability.Available, controller().availability(orders))
    }

    @Test
    fun `a missing channel is logged once`() = runTest {
        val controller: AndroidPermissionController = controller()

        repeat(3) { assertEquals(PermissionAvailability.Available, controller.availability(orders)) }

        assertEquals(1, warnings.messages.size, "${warnings.messages}")
    }

    @Test
    fun `the channel value shares the notification status and stored flags`() = runTest {
        application.declareInManifest(Manifest.permission.POST_NOTIFICATIONS)
        var rationale = true
        val controller: AndroidPermissionController = testController(
            application,
            storage,
            host = RecordingHost(answers = { false }),
            shouldShowRationale = { rationale },
        )

        assertEquals(PermissionStatus.Denied(explainFirst = true), controller.request(orders))
        rationale = false

        assertEquals(PermissionStatus.PermanentlyDenied, controller.check(CommonPermission.Notifications))
        assertEquals(PermissionStatus.PermanentlyDenied, controller.check(orders))
        assertEquals(PermissionStatus.PermanentlyDenied, controller.check(CommonPermission.NotificationChannel("chat")))
    }

    @Test
    fun `openSettings goes to the channel page only when the channel is what is off`() = runTest {
        val launched: MutableList<SystemScreenRequest> = mutableListOf()
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val controller: AndroidPermissionController = controller(launched = launched)
        fun actions(): List<String?> {
            assertTrue(controller.openSettings(orders))
            val request: SystemScreenRequest = launched.removeAt(launched.lastIndex)
            assertEquals(PermissionScreen(orders), request.kind)
            return request.candidates.map { it.action }
        }
        val appPage: List<String?> = listOf(
            Settings.ACTION_APP_NOTIFICATION_SETTINGS,
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        )

        assertEquals(appPage, actions(), "missing")
        createChannel()
        assertEquals(appPage, actions(), "on")

        manager.deleteNotificationChannel("orders")
        createChannel(importance = NotificationManager.IMPORTANCE_NONE)
        assertTrue(controller.openSettings(orders))
        val request: SystemScreenRequest = launched.removeAt(launched.lastIndex)
        assertEquals(listOf<String?>(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS) + appPage, request.candidates.map { it.action })
        assertEquals("orders", request.candidates.first().getStringExtra(Settings.EXTRA_CHANNEL_ID))
        assertEquals(application.packageName, request.candidates.first().getStringExtra(Settings.EXTRA_APP_PACKAGE))

        manager.deleteNotificationChannel("orders")
        createGroup(blocked = true)
        createChannel(importance = NotificationManager.IMPORTANCE_NONE, group = "shop")
        assertEquals(appPage, actions(), "group off")
    }

    @Test
    fun `openSettings goes to the app page while the notification grant is missing`() = runTest {
        createChannel(importance = NotificationManager.IMPORTANCE_NONE)
        val cases: List<Triple<Int, Boolean, Boolean>> = listOf(
            // level, app switch on, POST_NOTIFICATIONS granted
            Triple(Build.VERSION_CODES.S, false, false),
            Triple(Build.VERSION_CODES.TIRAMISU, true, false),
            Triple(Build.VERSION_CODES.TIRAMISU, false, true),
        )
        for ((sdk, enabled, granted) in cases) {
            if (granted) {
                shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            }
            val launched: MutableList<SystemScreenRequest> = mutableListOf()
            val controller: AndroidPermissionController = testController(
                application,
                storage,
                sdkInt = sdk,
                notificationsEnabled = { enabled },
                launchScreen = { launched += it; true },
            )

            assertTrue(controller.openSettings(orders))

            assertEquals(
                Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                launched.single().candidates.first().action,
                "API $sdk, app switch $enabled, granted $granted",
            )
        }
    }

    @Test
    fun `NFC status follows the manifest and an undeclared one is logged once`() = runTest {
        application.declareInManifest()
        val undeclared: AndroidPermissionController = testController(
            application,
            storage,
            declaredPermissions = { emptySet() },
            logger = warnings,
        )
        repeat(3) { assertEquals(PermissionStatus.Unavailable, undeclared.check(CommonPermission.Nfc)) }
        assertEquals(1, warnings.messages.size, "${warnings.messages}")

        shadowOf(application).grantPermissions(Manifest.permission.NFC)
        assertEquals(PermissionStatus.Granted, controller().check(CommonPermission.Nfc))
        assertEquals(PermissionStatus.Granted, controller().request(CommonPermission.Nfc))
        assertEquals(RequestSurface.None, controller().requestSurface(CommonPermission.Nfc, PermissionStatus.Granted))
    }

    @Test
    fun `NFC availability reads the feature, the adapter and the switch`() = runTest {
        setNfc(feature = false)
        assertEquals(PermissionAvailability.HardwareAbsent, controller().availability(CommonPermission.Nfc))
        setNfc(enabled = false)
        assertEquals(nfcOff, controller().availability(CommonPermission.Nfc))
        setNfc(enabled = true)
        assertEquals(PermissionAvailability.Available, controller().availability(CommonPermission.Nfc))
        ShadowNfcAdapter.setNfcHardwareExists(false)
        assertEquals(PermissionAvailability.HardwareAbsent, controller().availability(CommonPermission.Nfc))
    }

    @Test
    fun `a throwing channel or NFC read reads Available and is logged once each`() = runTest {
        setNfc()
        val controller: AndroidPermissionController = throwingController()

        repeat(3) {
            assertEquals(PermissionAvailability.Available, controller.availability(orders))
            assertEquals(PermissionAvailability.Available, controller.availability(CommonPermission.Nfc))
        }

        assertEquals(2, warnings.messages.size, "${warnings.messages}")
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    fun `NFC settings below Android 10 are the settings screen`() = assertNfcScreens(listOf(Settings.ACTION_NFC_SETTINGS))

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `NFC settings from Android 10 offer the panel first`() =
        assertNfcScreens(listOf(Settings.Panel.ACTION_NFC, Settings.ACTION_NFC_SETTINGS))

    private fun assertNfcScreens(actions: List<String>) {
        val launched: MutableList<SystemScreenRequest> = mutableListOf()

        assertTrue(controller(launched = launched).openServiceSettings(DeviceService.Nfc))

        assertEquals(ServiceSettingsScreen(DeviceService.Nfc), launched.single().kind)
        assertEquals(actions, launched.single().candidates.map { it.action })

        val unresolved: AndroidPermissionController = testController(
            application,
            storage,
            launchScreen = { it.startFirstResolvable { throw ActivityNotFoundException() } },
        )
        assertFalse(unresolved.openServiceSettings(DeviceService.Nfc))
    }

    private fun throwingController(): AndroidPermissionController = AndroidPermissionController(
        context = application,
        host = RecordingHost(),
        storage = storage as KeyValueStorage,
        keyPrefix = "test",
        logger = warnings,
        sdkInt = Build.VERSION_CODES.TIRAMISU,
        targetSdk = Build.VERSION_CODES.TIRAMISU,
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
        specialAccesses = SpecialAccesses(application, warnings) { null },
        resultGrants = ResultGrants(application, warnings),
        nfcState = { throw SecurityException("NFC") },
        channelState = { error("notification service died") },
    )
}
