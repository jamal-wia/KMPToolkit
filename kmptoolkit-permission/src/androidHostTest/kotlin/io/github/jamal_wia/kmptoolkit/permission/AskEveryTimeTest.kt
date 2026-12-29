package io.github.jamal_wia.kmptoolkit.permission

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.storage.testing.InMemoryKeyValueStorage
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * "Ask every time", picked in system settings after a refusal, reads like a permanent denial: not
 * granted, no rationale, a remembered refusal. A request of a runtime dialog permission therefore
 * still asks the system, and a permanent denial answered at once changes nothing.
 */
@RunWith(AndroidJUnit4::class)
class AskEveryTimeTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val storage: InMemoryKeyValueStorage = InMemoryKeyValueStorage()

    @BeforeTest
    fun hasCamera() {
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
    }

    /** What the "user", or the system on their behalf, answers to the next dialog. */
    private var answer: Boolean = false
    private var silent: Boolean = false
    private var canShow: Boolean = true
    private var rationale: Boolean? = false

    /** What the rationale reads once a dialog was answered, when it differs from before. */
    private var rationaleAfterAnswer: Boolean? = null
    private var changesRationale: Boolean = false

    private val launches: MutableList<List<String>> = mutableListOf()

    /** Runs as the host is asked to launch: a place to lose the activity. */
    private var onLaunch: () -> Unit = {}

    private val host: PermissionRequestHost = object : PermissionRequestHost {
        override fun launch(androidPermissions: List<String>, onResult: (Map<String, Boolean>) -> Unit): Boolean {
            launches += androidPermissions
            onLaunch()
            if (!canShow) return false
            if (changesRationale) rationale = rationaleAfterAnswer
            if (answer) shadowOf(application).grantPermissions(*androidPermissions.toTypedArray())
            onResult(if (silent) emptyMap() else androidPermissions.associateWith { answer })
            return true
        }

        override fun launchForResult(intent: Intent, onResult: (resultCode: Int) -> Unit): Boolean =
            error("no screen is expected: $intent")
    }

    private fun controller(sdk: Int = Build.VERSION_CODES.TIRAMISU): AndroidPermissionController =
        testController(application, storage, host = host, sdkInt = sdk, shouldShowRationale = { rationale })

    /** Refused once through the dialog, then a second time, which Android makes permanent. */
    private suspend fun AndroidPermissionController.refuseForGood(permission: Permission) {
        rationale = true
        request(permission)
        rationale = false
        assertEquals(PermissionStatus.PermanentlyDenied, check(permission))
        launches.clear()
    }

    @Test
    fun `a remembered refusal is asked again and an instant answer records nothing`(): TestResult = runTest {
        val controller: AndroidPermissionController = controller()
        for (permission: Permission in listOf(CommonPermission.Camera, CommonPermission.Microphone, CommonPermission.Location)) {
            controller.refuseForGood(permission)
            val written: List<String> = storage.writes
            val stored: Map<String, String> = storage.contents

            assertEquals(PermissionStatus.PermanentlyDenied, controller.request(permission), "$permission")
            assertEquals(PermissionStatus.PermanentlyDenied, controller.request(permission), "$permission again")

            assertEquals(2, launches.size, "$permission: the system is asked each time")
            assertEquals(written, storage.writes, "$permission: nothing is written")
            assertEquals(stored, storage.contents, "$permission: nothing changes")
            assertEquals(PermissionStatus.PermanentlyDenied, controller.check(permission), "$permission")
        }
    }

    @Test
    fun `a grant in the dialog is a normal grant and clears the refusal`(): TestResult = runTest {
        val controller: AndroidPermissionController = controller()
        controller.refuseForGood(CommonPermission.Camera)
        answer = true

        assertEquals(PermissionStatus.Granted, controller.request(CommonPermission.Camera))

        assertTrue(storage.contents.isEmpty(), "both flags are cleared: ${storage.contents}")
        // "Only this time" ends: the grant is gone and nothing remembered makes it permanent.
        shadowOf(application).denyPermissions(Manifest.permission.CAMERA)
        assertEquals(PermissionStatus.NotDetermined, controller.check(CommonPermission.Camera))
    }

    @Test
    fun `a refusal the user made in the dialog shows in the rationale`(): TestResult = runTest {
        val controller: AndroidPermissionController = controller()
        controller.refuseForGood(CommonPermission.Camera)
        changesRationale = true
        rationaleAfterAnswer = true

        assertEquals(PermissionStatus.Denied(explainFirst = true), controller.request(CommonPermission.Camera))
    }

    @Test
    fun `an asked entry of an old version records no new refusal`(): TestResult = runTest {
        storage.put("test.asked.${CommonPermission.Camera.id}", "true")
        val written: List<String> = storage.writes

        assertEquals(PermissionStatus.PermanentlyDenied, controller().request(CommonPermission.Camera))

        assertEquals(1, launches.size)
        assertEquals(written, storage.writes)
    }

    @Test
    fun `an instant answer records nothing for the entries that share the permission`(): TestResult = runTest {
        storage.put("test.asked.${CommonPermission.PhotoLibrary.id}", "true")
        val written: List<String> = storage.writes
        val controller: AndroidPermissionController = controller(Build.VERSION_CODES.S_V2)

        assertEquals(PermissionStatus.PermanentlyDenied, controller.request(CommonPermission.PhotoLibrary))

        assertEquals(written, storage.writes)
        assertEquals(PermissionStatus.NotDetermined, controller.check(CommonPermission.AudioLibrary))
    }

    @Test
    fun `with no activity to read the rationale from, the status stays permanent`(): TestResult = runTest {
        val controller: AndroidPermissionController = controller()
        controller.refuseForGood(CommonPermission.Camera)
        changesRationale = true
        rationaleAfterAnswer = null

        assertEquals(PermissionStatus.PermanentlyDenied, controller.request(CommonPermission.Camera))
    }

    @Test
    fun `an interrupted or unshown request leaves the status and the flags`(): TestResult = runTest {
        val controller: AndroidPermissionController = controller()
        controller.refuseForGood(CommonPermission.Camera)
        val written: List<String> = storage.writes

        silent = true
        assertEquals(PermissionStatus.PermanentlyDenied, controller.request(CommonPermission.Camera))
        canShow = false
        assertEquals(PermissionStatus.PermanentlyDenied, controller.request(CommonPermission.Camera))

        assertEquals(written, storage.writes)
    }

    @Test
    fun `an interrupted or unshown request with no activity to ask stays permanent`(): TestResult = runTest {
        val controller: AndroidPermissionController = controller()
        controller.refuseForGood(CommonPermission.Camera)
        controller.refuseForGood(CommonPermission.Microphone)
        val both: List<Permission> = listOf(CommonPermission.Camera, CommonPermission.Microphone)
        val permanent: Map<Permission, PermissionStatus> = both.associateWith { PermissionStatus.PermanentlyDenied }
        changesRationale = true
        rationaleAfterAnswer = null

        silent = true
        assertEquals(PermissionStatus.PermanentlyDenied, controller.request(CommonPermission.Camera))
        rationale = false
        assertEquals(permanent, controller.request(both))
    }

    @Test
    fun `an unshown request that loses the activity stays permanent`(): TestResult = runTest {
        val controller: AndroidPermissionController = controller()
        controller.refuseForGood(CommonPermission.Camera)
        controller.refuseForGood(CommonPermission.Microphone)
        val both: List<Permission> = listOf(CommonPermission.Camera, CommonPermission.Microphone)
        canShow = false
        changesRationale = false
        onLaunch = { rationale = null }

        assertEquals(PermissionStatus.PermanentlyDenied, controller.request(CommonPermission.Camera))
        rationale = false
        assertEquals(both.associateWith { PermissionStatus.PermanentlyDenied }, controller.request(both))
    }

    @Test
    fun `a batch puts permanent refusals into the shared request and records only the new one`(): TestResult = runTest {
        val controller: AndroidPermissionController = controller()
        controller.refuseForGood(CommonPermission.Camera)

        val results: Map<Permission, PermissionStatus> =
            controller.request(listOf(CommonPermission.Camera, CommonPermission.Microphone))

        assertEquals(listOf(listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)), launches.toList())
        assertEquals(PermissionStatus.PermanentlyDenied, results[CommonPermission.Camera])
        assertEquals(PermissionStatus.NotDetermined, results[CommonPermission.Microphone])
        assertEquals("dialog-shown", storage.contents["test.asked.${CommonPermission.Microphone.id}"])
    }

    @Test
    fun `a batch of permanent refusals only is still asked, once`(): TestResult = runTest {
        val controller: AndroidPermissionController = controller()
        controller.refuseForGood(CommonPermission.Camera)
        controller.refuseForGood(CommonPermission.Microphone)
        val written: List<String> = storage.writes

        val results: Map<Permission, PermissionStatus> =
            controller.request(listOf(CommonPermission.Camera, CommonPermission.Microphone))

        assertEquals(1, launches.size)
        assertEquals(setOf(PermissionStatus.PermanentlyDenied), results.values.toSet())
        assertEquals(written, storage.writes)
    }

    @Test
    fun `background location is asked again only on top of its foreground permission`(): TestResult = runTest {
        val controller: AndroidPermissionController = controller(Build.VERSION_CODES.Q)
        shadowOf(application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        controller.refuseForGood(CommonPermission.LocationBackground)

        controller.request(CommonPermission.LocationBackground)
        assertEquals(1, launches.size)
        assertTrue(controller.mayPromptWhenPermanentlyDenied(CommonPermission.LocationBackground))

        shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        controller.request(CommonPermission.LocationBackground)
        assertEquals(1, launches.size, "without foreground location there is nothing to ask")
        assertFalse(controller.mayPromptWhenPermanentlyDenied(CommonPermission.LocationBackground))
    }

    @Test
    fun `the notification switch and roles stay a matter for settings`(): TestResult = runTest {
        val off: AndroidPermissionController = testController(
            application,
            storage,
            host = host,
            sdkInt = Build.VERSION_CODES.S_V2,
            notificationsEnabled = { false },
        )

        assertEquals(PermissionStatus.PermanentlyDenied, off.request(CommonPermission.Notifications))
        assertTrue(off.request(listOf(CommonPermission.Notifications, CommonPermission.Camera)).isNotEmpty())
        assertEquals(listOf(listOf(Manifest.permission.CAMERA)), launches.toList(), "the switch is never in a dialog")
        assertFalse(off.mayPromptWhenPermanentlyDenied(CommonPermission.Notifications))
        assertNull(storage.contents["test.asked.${CommonPermission.Notifications.id}"])
    }

    @Test
    fun `only a permission asked in a dialog over the app may prompt from a permanent denial`(): TestResult = runTest {
        val controller: AndroidPermissionController = controller()

        assertTrue(controller.mayPromptWhenPermanentlyDenied(CommonPermission.Camera))
        assertTrue(controller.mayPromptWhenPermanentlyDenied(CommonPermission.Microphone))
        assertTrue(controller.mayPromptWhenPermanentlyDenied(CommonPermission.Location))
        // Answered on a settings screen from API 30.
        assertFalse(controller.mayPromptWhenPermanentlyDenied(CommonPermission.LocationBackground))
        assertFalse(controller.mayPromptWhenPermanentlyDenied(AndroidPermission.Role.Home))
        for (access: Permission in AndroidPermission.specialAccesses) {
            assertFalse(controller.mayPromptWhenPermanentlyDenied(access), "$access")
        }
    }

    @Test
    fun `a flow asks once on the return from settings and reports a permanent refusal as still missing`(): TestResult =
        runTest {
            val controller: AndroidPermissionController = controller()
            controller.refuseForGood(CommonPermission.Camera)
            val flow = PermissionRequestFlow(
                CommonPermission.Camera,
                controller,
                ExplanationPolicy(stillMissingAfterSettings = true),
            )
            flow.start()
            flow.explanationAccepted()
            assertEquals(PermissionFlowState.AwaitingReturnFromSettings(ExplanationMoment.SettingsOnly), flow.state.value)

            assertEquals(
                PermissionFlowState.AwaitingExplanation(
                    ExplanationMoment.StillMissingAfterSettings(ExplanationMoment.SettingsOnly),
                    ExplanationNext.AppSettings,
                ),
                flow.refresh(),
            )
            flow.refresh()
            assertEquals(1, launches.size)
        }

    @Test
    fun `a flow ends granted when Ask every time shows the dialog on the return`(): TestResult = runTest {
        val controller: AndroidPermissionController = controller()
        controller.refuseForGood(CommonPermission.Camera)
        val flow = PermissionRequestFlow(CommonPermission.Camera, controller)
        flow.start()
        flow.explanationAccepted()
        answer = true

        assertEquals(PermissionFlowState.Granted, flow.refresh())
    }
}
