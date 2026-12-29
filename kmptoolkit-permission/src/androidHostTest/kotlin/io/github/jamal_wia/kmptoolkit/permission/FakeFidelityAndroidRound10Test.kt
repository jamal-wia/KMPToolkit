package io.github.jamal_wia.kmptoolkit.permission

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.location.LocationManager
import android.nfc.NfcAdapter
import io.github.jamal_wia.kmptoolkit.activity.SystemScreenKind
import io.github.jamal_wia.kmptoolkit.activity.SystemScreenRequest
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.permission.FidelityScenarios.runAll
import io.github.jamal_wia.kmptoolkit.permission.testing.FakePermissionController
import io.github.jamal_wia.kmptoolkit.storage.testing.InMemoryKeyValueStorage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNfcAdapter
import org.robolectric.util.ReflectionHelpers

/** The real Android controller as a [FidelityWorld]: dialogs go through a host the test holds up and answers. */
class AndroidWorld(private val app: Application) : ChannelWorld {

    override fun channelSwitches(channel: CommonPermission.NotificationChannel, channelOn: Boolean, groupOn: Boolean) {
        val manager: NotificationManager = app.getSystemService(NotificationManager::class.java)
        val group = NotificationChannelGroup("shop", "Shop")
        ReflectionHelpers.callInstanceMethod<Any>(
            group,
            "setBlocked",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, !groupOn),
        )
        manager.createNotificationChannelGroup(group)
        if (manager.getNotificationChannel(channel.channelId) == null) {
            val created = NotificationChannel(channel.channelId, "Orders", NotificationManager.IMPORTANCE_DEFAULT)
            created.group = "shop"
            manager.createNotificationChannel(created)
        }
        // What the user's switch does: the app cannot change an existing channel by creating it again.
        manager.getNotificationChannel(channel.channelId).importance =
            if (channelOn) NotificationManager.IMPORTANCE_DEFAULT else NotificationManager.IMPORTANCE_NONE
    }

    private val answers: MutableMap<String, Boolean> = mutableMapOf()
    private val pending: MutableList<Pair<List<String>, (Map<String, Boolean>) -> Unit>> = mutableListOf()
    private var holding: Boolean = false
    private var canOpen: Boolean = true
    private val screens: MutableList<SystemScreenRequest> = mutableListOf()
    private val resumes: ResumeListeners = ResumeListeners()
    val host: RecordingHost = object : RecordingHost() {
        override fun launch(androidPermissions: List<String>, onResult: (Map<String, Boolean>) -> Unit): Boolean {
            groups += androidPermissions
            if (holding) pending += androidPermissions to onResult else deliver(androidPermissions, onResult)
            return true
        }
    }

    private var rationale: Boolean = false
    private var revoked: Boolean = false
    private var declared: Set<String>? = null

    override val controller: PermissionController = testController(
        app, InMemoryKeyValueStorage(), host, resumeListeners = resumes,
        launchScreen = { request -> screens += request; canOpen },
        shouldShowRationale = { rationale },
        isRevokedByPolicy = { revoked },
        declaredPermissions = { declared },
    )

    init {
        // Robolectric starts with no hardware at all.
        cameraPresent(true)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LOCATION, true)
        locationService(true)
        // NFC is the manifest's and the device's: declared, present and switched on.
        shadowOf(app).grantPermissions(Manifest.permission.NFC)
        nfcReaderPresent(true)
    }

    override val supported: Set<PreState> = PreState.entries.toSet()

    override val dialogsShown: Int get() = host.launchCount

    override suspend fun setUp(permission: Permission, state: PreState) {
        when (state) {
            PreState.Granted -> grantInSettings(permission)
            PreState.Restricted -> revoked = true
            PreState.Unavailable -> declared = emptySet()
            PreState.DeniedWithRationale -> {
                val keep: Boolean? = answers[string(permission)]
                answers[string(permission)] = false
                rationale = true
                controller.request(permission)
                answers[string(permission)] = keep ?: false
            }
            PreState.PermanentlyDenied -> {
                val keep: Boolean? = answers[string(permission)]
                answers[string(permission)] = false
                rationale = true
                controller.request(permission)
                rationale = false
                controller.request(permission)
                answers[string(permission)] = keep ?: false
            }
        }
    }

    private fun string(p: Permission): String = when (p) {
        CommonPermission.Camera -> Manifest.permission.CAMERA
        CommonPermission.Microphone -> Manifest.permission.RECORD_AUDIO
        else -> error("$p")
    }

    private fun deliver(strings: List<String>, onResult: (Map<String, Boolean>) -> Unit) {
        val yes: List<String> = strings.filter { answers[it] == true }
        shadowOf(app).grantPermissions(*yes.toTypedArray())
        onResult(strings.associateWith { it in yes })
    }

    override fun willAnswer(permission: Permission, grant: Boolean) {
        answers[string(permission)] = grant
    }

    override fun hold(on: Boolean) {
        holding = on
    }

    override fun answerHeld() {
        holding = false
        val now: List<Pair<List<String>, (Map<String, Boolean>) -> Unit>> = pending.toList()
        pending.clear()
        now.forEach { (strings, onResult) -> deliver(strings, onResult) }
    }

    override fun settingsOpenable(can: Boolean) {
        canOpen = can
    }

    override val settingsOpened: Int get() = screens.size

    /** Which screens the controller asked for, oldest first. */
    val screenKinds: List<SystemScreenKind> get() = screens.map { it.kind }

    override fun grantInSettings(permission: Permission) {
        if (permission is CommonPermission.NotificationChannel) {
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        } else if (permission == CommonPermission.Location) {
            shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        } else {
            shadowOf(app).grantPermissions(string(permission))
        }
    }

    override fun locationService(on: Boolean) {
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(on)
    }

    override fun cameraPresent(present: Boolean) {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, present)
    }

    override fun nfcReaderPresent(present: Boolean) {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_NFC, present)
        ShadowNfcAdapter.setNfcHardwareExists(true)
        shadowOf(NfcAdapter.getDefaultAdapter(app)).setEnabled(true)
    }

    override fun returnToApp() {
        resumes.fire()
    }

    override suspend fun settle() {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
    }
}

/**
 * Fake fidelity, Android half: one scripted user plays the same scenarios against the real Android controller and
 * against [io.github.jamal_wia.kmptoolkit.permission.testing.FakePermissionController]; everything a caller can see
 * (granted or not, observed values, completion order, who waits for whom) must be the same, since the testing docs
 * claim the double "models the OS in the ways that matter".
 */
@RunWith(AndroidJUnit4::class)
class FakeFidelityAndroidRound10Test {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun transcripts(real: Boolean): Map<String, List<String>> = runBlocking {
        withTimeout(30_000) {
            runAll {
                shadowOf(app).denyPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
                if (real) AndroidWorld(app) else FakeWorld { repeat(20) { yield() } }
            }
        }
    }

    @Test
    fun `every scenario reads the same on the real Android controller and on the fake`() {
        val fake: Map<String, List<String>> = transcripts(real = false)
        val real: Map<String, List<String>> = transcripts(real = true)
        for ((name, lines) in fake) {
            // The one scenario the fake does not follow is kept in suspects/r10-S1.kt, not asserted here.
            if (name == "cancelThenAnswered") continue
            assertEquals(lines, real[name], "scenario $name: fake on the left, real on the right")
        }
    }

    @Test
    fun `a request from a state that shows no system UI reads the same on the real Android controller and on the fake`() {
        runBlocking {
            withTimeout(30_000) {
                for (state in PreState.entries) {
                    shadowOf(app).denyPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
                    val fake: List<String> = noUiRequest(FakeWorld { repeat(20) { yield() } }, state)
                    shadowOf(app).denyPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
                    val real: List<String> = noUiRequest(AndroidWorld(app), state)
                    if (state == PreState.DeniedWithRationale) {
                        // A refusal that may be explained shows the dialog again: the answer the user scripted.
                        assertEquals(listOf("before:Denied", "request:Granted", "batch:Granted"), real.take(3), "$state real")
                        assertEquals(real.take(3), fake.take(3), "$state fake")
                    } else {
                        assertEquals(fake.filterNot { it.startsWith("dialogsShown") }, real.filterNot { it.startsWith("dialogsShown") }, "$state")
                        // A permanent refusal is still launched, once per call: "Ask every time" reads the same.
                        val launched: Int = if (state == PreState.PermanentlyDenied) 2 else 0
                        assertEquals("dialogsShown:$launched", real.last { it.startsWith("dialogsShown") }, "$state: launches")
                    }
                }
            }
        }
    }

    private fun denyAll() {
        shadowOf(app).denyPermissions(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
    }

    @Test
    fun `availability, surfaces and service settings read the same on the real Android controller and on the fake`() {
        runBlocking {
            withTimeout(30_000) {
                denyAll()
                val fake: Map<String, List<String>> =
                    FidelityScenarios.runDeviceScenarios { FakeDeviceWorld(FakeWorld { repeat(20) { yield() } }) }
                val worlds: MutableList<AndroidWorld> = mutableListOf()
                val real: Map<String, List<String>> = FidelityScenarios.runDeviceScenarios {
                    denyAll()
                    AndroidWorld(app).also { worlds += it }
                }
                assertTranscripts(fake, real, "Android")
                assertEquals(
                    setOf<SystemScreenKind>(ServiceSettingsScreen(DeviceService.Location)),
                    worlds.flatMap { it.screenKinds }.toSet(),
                    "the service scenarios must open the location switch, not another screen",
                )
                val refused = AndroidWorld(app)
                denyAll()
                refused.setUp(CommonPermission.Camera, PreState.DeniedWithRationale)
                assertEquals(
                    RequestSurface.SystemDialog,
                    refused.controller.requestSurface(CommonPermission.Camera, refused.controller.check(CommonPermission.Camera)),
                )
            }
        }
    }

    @Test
    fun `a switched off channel and group read the same on the real Android controller and on the fake`() {
        runBlocking {
            withTimeout(30_000) {
                val fake: List<String> = FidelityScenarios.switchedChannel(
                    FakeDeviceWorld(FakeWorld { repeat(20) { yield() } }),
                )
                val real: List<String> = FidelityScenarios.switchedChannel(AndroidWorld(app))
                assertEquals(fake, real)
            }
        }
    }

    @Test
    fun `a special access leaves the app for a system screen on the real Android controller and on the scripted fake`() {
        runBlocking {
            val special: Permission = AndroidPermission.Overlay
            val real: PermissionController = AndroidWorld(app).controller
            val fake = FakePermissionController()
            fake.setStatus(special, real.check(special))
            fake.setRequestSurface(special, RequestSurface.SystemScreen)

            val expected: PermissionFlowState = PermissionFlowState.AwaitingExplanation(
                ExplanationMoment.BeforeSettingsScreen,
                ExplanationNext.SystemScreen,
            )
            assertEquals(expected, PermissionRequestFlow(special, real).start())
            assertEquals(expected, PermissionRequestFlow(special, fake).start())
        }
    }

    @Test
    fun `an approximate location can be widened by a dialog on the real Android controller and on the scripted fake`() {
        runBlocking {
            denyAll()
            shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
            val real: PermissionController = AndroidWorld(app).controller
            val fake = FakePermissionController()
            fake.setStatus(CommonPermission.Location, PermissionStatus.Limited)
            fake.setRequestSurface(CommonPermission.Location, RequestSurface.SystemDialog)
            fake.scriptRequest(CommonPermission.Location, PermissionStatus.Granted)

            for (controller: PermissionController in listOf(real, fake)) {
                assertEquals(PermissionStatus.Limited, controller.check(CommonPermission.Location))
                assertEquals(
                    RequestSurface.SystemDialog,
                    controller.requestSurface(CommonPermission.Location, PermissionStatus.Limited),
                )
            }
        }
    }

    @Test
    fun `the real controller keeps the answer of a dialog whose caller was cancelled and the next check sees it`() {
        // 04-api-reference, Cancellation: the user's answer still reaches the OS, the next check sees what happened.
        assertEquals(
            listOf("cancelled:true", "beforeAnswer:notGranted", "afterAnswer:granted"),
            transcripts(real = true).getValue("cancelThenAnswered"),
        )
    }
}
