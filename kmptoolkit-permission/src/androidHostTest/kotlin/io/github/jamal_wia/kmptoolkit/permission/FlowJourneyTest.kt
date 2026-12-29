package io.github.jamal_wia.kmptoolkit.permission

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.activity.SystemScreenRequest
import io.github.jamal_wia.kmptoolkit.storage.testing.InMemoryKeyValueStorage
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * `PermissionRequestFlow` over the real Android controller, walking the documented rows end to end:
 * refusal, rationale, the second refusal, the trip to settings and back, and the paths that decline.
 *
 * | 7.x | now |
 * |---|---|
 * | `Denied` after a system refusal | `NotGranted(RefusedInSystemUi)` |
 * | `AwaitingRationale` | `AwaitingExplanation(AfterRefusal, SystemDialog)`; a special access: `(BeforeSettingsScreen, SystemScreen)` |
 * | `rationaleDismissed()` to `Denied` | `explanationDeclined()` to `NotGranted(Declined(AfterRefusal))` |
 * | `refresh()` clears `Denied` | `refresh()` keeps `NotGranted`; `start()` brings the explanation back |
 * | `AwaitingSettings` | `AwaitingExplanation(SettingsOnly, AppSettings)` |
 * | `openSettings()` | `explanationAccepted()`, then `AwaitingReturnFromSettings(SettingsOnly)` |
 * | `settingsDeclined()` to `Denied` | `explanationDeclined()` to `NotGranted(Declined(SettingsOnly))`; a trip come back from empty handed is `NotGranted(StillMissingAfterSettings)` |
 * | `openSettings()` outside `AwaitingSettings` | `explanationAccepted()` with nothing asked opens nothing |
 */
@RunWith(AndroidJUnit4::class)
class FlowJourneyTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val camera: String = Manifest.permission.CAMERA
    private var rationale: Boolean? = false
    private val opened: MutableList<SystemScreenRequest> = mutableListOf()
    private var screenOpens: Boolean = true

    private val rationaleStep: PermissionFlowState =
        PermissionFlowState.AwaitingExplanation(ExplanationMoment.AfterRefusal, ExplanationNext.SystemDialog)
    private val settingsStep: PermissionFlowState =
        PermissionFlowState.AwaitingExplanation(ExplanationMoment.SettingsOnly, ExplanationNext.AppSettings)
    private val refused: PermissionFlowState =
        PermissionFlowState.NotGranted(NotGrantedReason.RefusedInSystemUi)

    private fun declinedAt(moment: ExplanationMoment): PermissionFlowState =
        PermissionFlowState.NotGranted(NotGrantedReason.Declined(moment))

    @BeforeTest
    fun hasCamera() {
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
    }

    /** A host that refuses, and (like the platform) starts asking for a rationale after the first refusal. */
    private val host: RecordingHost = object : RecordingHost(answers = { false }) {
        override fun launch(androidPermissions: List<String>, onResult: (Map<String, Boolean>) -> Unit): Boolean {
            val first: Boolean = launchCount == 0
            val launched: Boolean = super.launch(androidPermissions, onResult)
            if (first) rationale = true else rationale = false
            return launched
        }
    }

    private val controller: AndroidPermissionController = testController(
        context = application,
        storage = InMemoryKeyValueStorage(),
        host = host,
        sdkInt = Build.VERSION_CODES.TIRAMISU,
        shouldShowRationale = { rationale },
        launchScreen = { request -> opened += request; screenOpens },
    )

    @Test
    fun `refusal, rationale, second refusal, settings and the grant made there`() = runTest {
        shadowOf(application).denyPermissions(camera)
        val flow = PermissionRequestFlow(CommonPermission.Camera, controller)

        assertEquals(PermissionFlowState.Idle, flow.refresh())
        assertEquals(refused, flow.start(), "the first refusal")
        assertEquals(rationaleStep, flow.start(), "the OS now wants a rationale")
        assertEquals(declinedAt(ExplanationMoment.AfterRefusal), flow.explanationDeclined())
        assertEquals(declinedAt(ExplanationMoment.AfterRefusal), flow.refresh(), "refresh keeps the user's decision")
        assertEquals(rationaleStep, flow.start())
        assertEquals(settingsStep, flow.explanationAccepted(), "the second refusal is for good")
        assertEquals(1 + 1, host.launchCount)

        assertEquals(
            PermissionFlowState.AwaitingReturnFromSettings(ExplanationMoment.SettingsOnly),
            flow.explanationAccepted(),
        )
        assertEquals(CommonPermission.Camera, (opened.single().kind as PermissionScreen).permission)
        assertEquals(
            PermissionFlowState.NotGranted(NotGrantedReason.StillMissingAfterSettings(ExplanationMoment.SettingsOnly)),
            flow.refresh(),
            "back from settings with nothing changed",
        )
        assertEquals(3, host.launchCount, "the return asks once, for \"Ask every time\"")
        assertEquals(
            PermissionFlowState.NotGranted(NotGrantedReason.StillMissingAfterSettings(ExplanationMoment.SettingsOnly)),
            flow.explanationAccepted(),
        )
        assertEquals(1, opened.size, "accepting outside an explanation opens nothing")
        assertEquals(settingsStep, flow.start())
        assertEquals(declinedAt(ExplanationMoment.SettingsOnly), flow.explanationDeclined())
        assertEquals(declinedAt(ExplanationMoment.SettingsOnly), flow.explanationAccepted())
        assertEquals(1, opened.size)

        shadowOf(application).grantPermissions(camera)
        assertEquals(PermissionFlowState.Granted, flow.refresh())
        assertEquals(PermissionFlowState.Granted, flow.start())
        assertEquals(3, host.launchCount, "a granted permission shows nothing")
    }

    @Test
    fun `a request the host cannot show ends the flow as denied and asks again later`() = runTest {
        shadowOf(application).denyPermissions(camera)
        val silent = RecordingHost(answers = { false }, canLaunch = false)
        val silentController: AndroidPermissionController = testController(
            context = application,
            storage = InMemoryKeyValueStorage(),
            host = silent,
            sdkInt = Build.VERSION_CODES.TIRAMISU,
        )
        val flow = PermissionRequestFlow(CommonPermission.Camera, silentController)

        assertEquals(refused, flow.start())
        assertEquals(refused, flow.refresh(), "refresh keeps how the flow ended")
        assertEquals(PermissionStatus.NotDetermined, silentController.check(CommonPermission.Camera), "nothing was asked, nothing was refused")
        assertEquals(refused, flow.start(), "asks again from the ended state")
        assertEquals(2, silent.launchCount)
        assertEquals(PermissionFlowState.Idle, flow.reset())
        assertEquals(PermissionFlowState.Idle, flow.refresh())
        assertEquals(refused, flow.start())
        assertEquals(3, silent.launchCount)
    }

    @Test
    fun `every method outside its state returns the unchanged state`() = runTest {
        shadowOf(application).denyPermissions(camera)
        val flow = PermissionRequestFlow(CommonPermission.Camera, controller)

        assertEquals(PermissionFlowState.Idle, flow.explanationAccepted())
        assertEquals(PermissionFlowState.Idle, flow.explanationDeclined())
        assertEquals(PermissionFlowState.Idle, flow.reset())
        assertEquals(0, host.launchCount)
        assertEquals(0, opened.size)
    }

    @Test
    fun `a special access goes through the rationale step and the screen, never the settings step`() = runTest {
        shadowOf(application.packageManager).setCanRequestPackageInstalls(false)
        val flow = PermissionRequestFlow(AndroidPermission.InstallPackages, controller)

        assertEquals(
            PermissionFlowState.AwaitingExplanation(ExplanationMoment.BeforeSettingsScreen, ExplanationNext.SystemScreen),
            flow.start(),
            "never the settings-only step for a special access",
        )
        assertEquals(0, opened.size, "nothing opens before the user agrees")
    }
}
