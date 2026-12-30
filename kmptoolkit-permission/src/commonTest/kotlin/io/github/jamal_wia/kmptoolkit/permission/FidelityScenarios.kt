package io.github.jamal_wia.kmptoolkit.permission

import io.github.jamal_wia.kmptoolkit.permission.testing.FakePermissionController
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/**
 * A stage a scenario is played on: a real controller over a scripted platform, or [FakePermissionController].
 * The platform is described only through what a user can do (answer a dialog, grant in settings, come back to the
 * app), so one script runs against every implementation of [PermissionController] and the transcripts of what a
 * caller can observe are compared.
 */
interface FidelityWorld {
    val controller: PermissionController

    /** What the user answers to the next dialogs asked for [permission]. */
    fun willAnswer(permission: Permission, grant: Boolean)

    /** While `true`, a dialog stays on screen until [answerHeld]. */
    fun hold(on: Boolean)

    /** The user answers every dialog on screen; dialogs shown from now on are answered at once. */
    fun answerHeld()

    /** Whether the platform can open the settings screen. */
    fun settingsOpenable(can: Boolean)

    /** Settings screens handed to the platform so far. */
    val settingsOpened: Int

    /** The user turns [permission] on in settings. Nothing is observable before [returnToApp]. */
    fun grantInSettings(permission: Permission)

    /** The app is in front again. */
    fun returnToApp()

    /** Lets every launched coroutine run to its next suspension. */
    suspend fun settle()

    /** The states this world can put a permission into. */
    val supported: Set<PreState>

    /** Puts [permission] into [state] the way a user history would. */
    suspend fun setUp(permission: Permission, state: PreState)

    /** System dialogs shown so far, or -1 when the world cannot tell. */
    val dialogsShown: Int
}

/** A [FidelityWorld] whose device can be changed as well: its location switch and its camera. */
interface DeviceWorld : FidelityWorld {
    fun locationService(on: Boolean)

    fun cameraPresent(present: Boolean)

    fun nfcReaderPresent(present: Boolean)
}

/** A [DeviceWorld] whose notification channel can be switched off: Android and the fake, since iOS has no switch. */
interface ChannelWorld : DeviceWorld {
    fun channelSwitches(channel: CommonPermission.NotificationChannel, channelOn: Boolean, groupOn: Boolean)
}

/**
 * [FakeWorld] as a [DeviceWorld]. With [refusedWhileOff] it is scripted the way the fake's docs describe iOS, where
 * a location permission reads refused while the services are off.
 */
class FakeDeviceWorld(private val world: FakeWorld, private val refusedWhileOff: Boolean = false) :
    ChannelWorld, FidelityWorld by world {

    override fun channelSwitches(channel: CommonPermission.NotificationChannel, channelOn: Boolean, groupOn: Boolean) {
        world.fake.setAvailability(
            channel,
            when {
                !groupOn -> PermissionAvailability.NotificationChannelDisabled(groupBlocked = true)
                !channelOn -> PermissionAvailability.NotificationChannelDisabled(groupBlocked = false)
                else -> PermissionAvailability.Available
            },
        )
    }

    private var servicesOn: Boolean = true
    private var stored: PermissionStatus = PermissionStatus.NotDetermined

    private fun showLocation() {
        world.fake.setStatus(
            CommonPermission.Location,
            if (refusedWhileOff && !servicesOn) PermissionStatus.PermanentlyDenied else stored,
        )
    }

    override fun grantInSettings(permission: Permission) {
        if (permission == CommonPermission.Location) {
            stored = PermissionStatus.Granted
            showLocation()
        } else {
            world.grantInSettings(permission)
        }
    }

    override fun locationService(on: Boolean) {
        servicesOn = on
        showLocation()
        world.fake.setAvailability(
            CommonPermission.Location,
            if (on) {
                PermissionAvailability.Available
            } else {
                PermissionAvailability.ServiceDisabled(
                    DeviceService.Location,
                    canOpenSettings = true,
                    readsAsRefusal = refusedWhileOff,
                )
            },
        )
    }

    override fun cameraPresent(present: Boolean) {
        world.fake.setAvailability(
            CommonPermission.Camera,
            if (present) PermissionAvailability.Available else PermissionAvailability.HardwareAbsent,
        )
    }

    override fun nfcReaderPresent(present: Boolean) {
        world.fake.setStatus(CommonPermission.Nfc, PermissionStatus.Granted)
        world.fake.setAvailability(
            CommonPermission.Nfc,
            if (present) PermissionAvailability.Available else PermissionAvailability.HardwareAbsent,
        )
    }

    override fun settingsOpenable(can: Boolean) {
        world.settingsOpenable(can)
        world.fake.serviceSettingsAvailable = can
    }

    override val settingsOpened: Int get() = world.settingsOpened + world.fake.openedServiceSettings.size
}

/** Where a permission can stand before a request. */
enum class PreState { Granted, PermanentlyDenied, Restricted, Unavailable, DeniedWithRationale }

fun PermissionStatus.tag(): String = if (isGranted) "granted" else "notGranted"

/** The scenarios; each returns the transcript of what the caller observed. */
object FidelityScenarios {

    private val cam: Permission = CommonPermission.Camera
    private val mic: Permission = CommonPermission.Microphone

    suspend fun CoroutineScope.runAll(newWorld: () -> FidelityWorld): Map<String, List<String>> = linkedMapOf(
        "basic" to basic(newWorld(), this),
        "batch" to batch(newWorld(), this),
        "serialized" to serialized(newWorld(), this),
        "cancelThenAnswered" to cancelThenAnswered(newWorld(), this),
        "cancelQueued" to cancelQueued(newWorld(), this),
        "settings" to settings(newWorld(), this),
        "settingsTrip" to settingsTrip(newWorld(), this),
        "refusedThenGrantedLater" to refusedThenGrantedLater(newWorld(), this),
        "decidedRequestWaitsBehindDialog" to decidedRequestWaitsBehindDialog(newWorld(), this),
        "observeDeduplicates" to observeDeduplicates(newWorld(), this),
    )

    /** Availability, service settings and request surfaces: what the explanation moments are decided from. */
    suspend fun runDeviceScenarios(newWorld: () -> DeviceWorld): Map<String, List<String>> = linkedMapOf(
        "availability" to availability(newWorld()),
        "serviceSettings" to serviceSettings(newWorld()),
        "surfaces" to surfaces(newWorld),
        "serviceFlow" to serviceFlow(newWorld()),
        "serviceSettingsCannotOpen" to serviceSettingsCannotOpen(newWorld()),
        "serviceEnds" to serviceEnds(newWorld()),
        "cameraAbsentFlow" to cameraAbsentFlow(newWorld()),
        "nfc" to nfc(newWorld()),
        "notificationChannel" to notificationChannel(newWorld()),
    )

    private val location: Permission = CommonPermission.Location

    suspend fun availability(w: DeviceWorld): List<String> {
        val t: MutableList<String> = mutableListOf()
        suspend fun read(step: String) {
            t += "$step:${w.controller.availability(cam)},${w.controller.availability(location)}"
        }
        read("fresh")
        w.locationService(false)
        read("locationOff")
        w.grantInSettings(location)
        read("grantedWhileOff")
        t += "statusWhileOff:${w.controller.check(location).tag()}"
        w.locationService(true)
        w.cameraPresent(false)
        read("noCamera")
        w.cameraPresent(true)
        read("back")
        return t
    }

    suspend fun serviceSettings(w: DeviceWorld): List<String> {
        val t: MutableList<String> = mutableListOf()
        t += "open:${w.controller.openServiceSettings(DeviceService.Location)}"
        t += "opened:${w.settingsOpened}"
        w.settingsOpenable(false)
        t += "cannotOpen:${w.controller.openServiceSettings(DeviceService.Location)}"
        return t
    }

    suspend fun surfaces(newWorld: () -> DeviceWorld): List<String> {
        val t: MutableList<String> = mutableListOf()
        val fresh: DeviceWorld = newWorld()
        t += "NotDetermined:${fresh.controller.requestSurface(cam, fresh.controller.check(cam))}"
        for (state in PreState.entries - PreState.DeniedWithRationale) {
            val w: DeviceWorld = newWorld()
            w.setUp(cam, state)
            t += "$state:${w.controller.requestSurface(cam, w.controller.check(cam))}"
        }
        return t
    }

    private fun explaining(w: DeviceWorld, serviceDisabled: AvailabilityHandling): PermissionRequestFlow =
        PermissionRequestFlow(location, w.controller, ExplanationPolicy(serviceDisabled = serviceDisabled))

    suspend fun serviceFlow(w: DeviceWorld): List<String> {
        w.grantInSettings(location)
        w.locationService(false)
        val flow: PermissionRequestFlow = explaining(w, AvailabilityHandling.Explain)
        val t: MutableList<String> = mutableListOf("start:${flow.start()}", "accept:${flow.explanationAccepted()}")
        t += "opened:${w.settingsOpened}"
        t += "stillOff:${flow.refresh()}"
        flow.reset()
        flow.start()
        flow.explanationAccepted()
        w.locationService(true)
        w.returnToApp()
        t += "on:${flow.refresh()}"
        return t
    }

    suspend fun serviceSettingsCannotOpen(w: DeviceWorld): List<String> {
        w.grantInSettings(location)
        w.locationService(false)
        w.settingsOpenable(false)
        val flow: PermissionRequestFlow = explaining(w, AvailabilityHandling.Explain)
        flow.start()
        return listOf("accept:${flow.explanationAccepted()}")
    }

    suspend fun serviceEnds(w: DeviceWorld): List<String> {
        w.grantInSettings(location)
        w.locationService(false)
        return listOf(
            "end:${explaining(w, AvailabilityHandling.End).start()}",
            "ignore:${explaining(w, AvailabilityHandling.Ignore).start()}",
        )
    }

    suspend fun cameraAbsentFlow(w: DeviceWorld): List<String> {
        w.cameraPresent(false)
        return listOf("start:${PermissionRequestFlow(cam, w.controller).start()}")
    }

    /** NFC is never asked: what differs between devices is only whether there is a reader. */
    suspend fun nfc(w: DeviceWorld): List<String> {
        val nfc: Permission = CommonPermission.Nfc
        val t: MutableList<String> = mutableListOf()
        for (present in listOf(true, false)) {
            w.nfcReaderPresent(present)
            val status: PermissionStatus = w.controller.check(nfc)
            t += "status:${status.tag()}"
            t += "availability:${w.controller.availability(nfc)}"
            t += "surface:${w.controller.requestSurface(nfc, status)}"
            t += "request:${w.controller.request(nfc).tag()}"
            t += "flow:${PermissionRequestFlow(nfc, w.controller).start()}"
        }
        return t
    }

    /** A channel that is on: the flow that looks at it ends where the notification grant ends. */
    suspend fun notificationChannel(w: DeviceWorld): List<String> {
        val channel: Permission = CommonPermission.NotificationChannel("orders")
        w.grantInSettings(channel)
        val policy = ExplanationPolicy(notificationChannelDisabled = AvailabilityHandling.Explain)
        return listOf(
            "status:${w.controller.check(channel).tag()}",
            "availability:${w.controller.availability(channel)}",
            "flow:${PermissionRequestFlow(channel, w.controller, policy).start()}",
        )
    }

    /** A granted channel switched off, its group switched off, and both back on. */
    suspend fun switchedChannel(w: ChannelWorld): List<String> {
        val channel = CommonPermission.NotificationChannel("orders")
        w.grantInSettings(channel)
        val t: MutableList<String> = mutableListOf()
        for ((channelOn, groupOn) in listOf(false to true, true to false, false to false, true to true)) {
            w.channelSwitches(channel, channelOn, groupOn)
            t += "status:${w.controller.check(channel).tag()}"
            t += "availability:${w.controller.availability(channel)}"
            for (handling in AvailabilityHandling.entries) {
                val policy = ExplanationPolicy(notificationChannelDisabled = handling)
                t += "$handling:${PermissionRequestFlow(channel, w.controller, policy).start()}"
            }
        }
        return t
    }

    private fun CoroutineScope.watch(world: FidelityWorld, p: Permission, into: MutableList<String>): Job =
        launch { world.controller.observe(p).collect { into += "observed:${it.tag()}" } }

    suspend fun basic(w: FidelityWorld, scope: CoroutineScope): List<String> {
        val t: MutableList<String> = mutableListOf()
        val seen: MutableList<String> = mutableListOf()
        val job: Job = scope.watch(w, cam, seen)
        w.settle()
        t += "fresh:${w.controller.check(cam).tag()}"
        w.willAnswer(cam, true)
        t += "request:${w.controller.request(cam).tag()}"
        t += "check:${w.controller.check(cam).tag()}"
        t += "again:${w.controller.request(cam).tag()}"
        w.settle()
        t += seen
        job.cancel()
        return t
    }

    suspend fun batch(w: FidelityWorld, scope: CoroutineScope): List<String> {
        val t: MutableList<String> = mutableListOf()
        w.willAnswer(cam, true)
        w.willAnswer(mic, false)
        val result: Map<Permission, PermissionStatus> = w.controller.request(listOf(cam, mic, cam, mic))
        t += "keys:${result.keys.joinToString { it.id }}"
        t += result.entries.map { "${it.key.id}:${it.value.tag()}" }
        t += "after:${w.controller.check(cam).tag()},${w.controller.check(mic).tag()}"
        t += "empty:${w.controller.request(emptyList()).size}"
        return t
    }

    suspend fun serialized(w: FidelityWorld, scope: CoroutineScope): List<String> {
        val t: MutableList<String> = mutableListOf()
        val order: MutableList<String> = mutableListOf()
        w.willAnswer(cam, true)
        w.willAnswer(mic, false)
        w.hold(true)
        val r1: Deferred<PermissionStatus> = scope.async { w.controller.request(cam).also { order += "r1" } }
        w.settle()
        val r2: Deferred<PermissionStatus> = scope.async { w.controller.request(mic).also { order += "r2" } }
        w.settle()
        t += "whileUp:${r1.isCompleted},${r2.isCompleted}"
        w.answerHeld()
        w.settle()
        t += "after:${r1.await().tag()},${r2.await().tag()}"
        t += "order:$order"
        return t
    }

    suspend fun cancelThenAnswered(w: FidelityWorld, scope: CoroutineScope): List<String> {
        val t: MutableList<String> = mutableListOf()
        w.willAnswer(cam, true)
        w.hold(true)
        val job: Job = scope.launch { w.controller.request(cam) }
        w.settle()
        job.cancel()
        w.settle()
        t += "cancelled:${job.isCancelled}"
        t += "beforeAnswer:${w.controller.check(cam).tag()}"
        w.answerHeld()
        w.settle()
        t += "afterAnswer:${w.controller.check(cam).tag()}"
        return t
    }

    suspend fun cancelQueued(w: FidelityWorld, scope: CoroutineScope): List<String> {
        val t: MutableList<String> = mutableListOf()
        w.willAnswer(cam, true)
        w.willAnswer(mic, true)
        w.hold(true)
        val r1: Deferred<PermissionStatus> = scope.async { w.controller.request(cam) }
        w.settle()
        val r2: Job = scope.launch { w.controller.request(mic) }
        w.settle()
        r2.cancel()
        w.settle()
        w.answerHeld()
        w.settle()
        t += "first:${r1.await().tag()}"
        t += "queuedCancelledNeverAsked:${w.controller.check(mic).tag()}"
        return t
    }

    suspend fun settings(w: FidelityWorld, scope: CoroutineScope): List<String> {
        val t: MutableList<String> = mutableListOf()
        t += "open:${w.controller.openSettings(cam)}"
        t += "opened:${w.settingsOpened}"
        w.settingsOpenable(false)
        t += "cannotOpen:${w.controller.openSettings(cam)}"
        return t
    }

    suspend fun settingsTrip(w: FidelityWorld, scope: CoroutineScope): List<String> {
        val t: MutableList<String> = mutableListOf()
        val seen: MutableList<String> = mutableListOf()
        val job: Job = scope.watch(w, cam, seen)
        w.settle()
        w.grantInSettings(cam)
        w.settle()
        // Not compared before returnToApp: the fake re-emits at setStatus, which its docs state; a real
        // controller re-reads at the next resume.
        w.returnToApp()
        w.settle()
        t += seen
        t += "check:${w.controller.check(cam).tag()}"
        job.cancel()
        return t
    }

    /** A request that would show nothing still waits for the one in flight: "two prompts never overlap". */
    suspend fun decidedRequestWaitsBehindDialog(w: FidelityWorld, scope: CoroutineScope): List<String> {
        val t: MutableList<String> = mutableListOf()
        w.setUp(mic, PreState.Granted)
        w.willAnswer(cam, true)
        w.hold(true)
        val r1: Deferred<PermissionStatus> = scope.async { w.controller.request(cam) }
        w.settle()
        val r2: Deferred<PermissionStatus> = scope.async { w.controller.request(mic) }
        w.settle()
        t += "whileUp:${r1.isCompleted},${r2.isCompleted}"
        w.answerHeld()
        w.settle()
        t += "after:${r1.await().tag()},${r2.await().tag()}"
        return t
    }

    /** "emits the current status on collection, then each *different* status". */
    suspend fun observeDeduplicates(w: FidelityWorld, scope: CoroutineScope): List<String> {
        val seen: MutableList<String> = mutableListOf()
        val job: Job = scope.watch(w, cam, seen)
        w.settle()
        w.returnToApp()
        w.settle()
        w.grantInSettings(cam)
        w.returnToApp()
        w.settle()
        w.grantInSettings(cam)
        w.returnToApp()
        w.settle()
        job.cancel()
        return seen
    }

    suspend fun refusedThenGrantedLater(w: FidelityWorld, scope: CoroutineScope): List<String> {
        val t: MutableList<String> = mutableListOf()
        w.willAnswer(cam, false)
        t += "refused:${w.controller.request(cam).tag()}"
        w.willAnswer(cam, true)
        t += "check:${w.controller.check(cam).tag()}"
        w.grantInSettings(cam)
        w.returnToApp()
        t += "afterSettings:${w.controller.check(cam).tag()}"
        return t
    }
}

/** A request from a state that shows no system UI returns that state at once and shows nothing. */
suspend fun noUiRequest(w: FidelityWorld, state: PreState): List<String> {
    // A state that shows nothing ignores the script: the user would say no, and the answer must still be the state.
    w.willAnswer(CommonPermission.Camera, state == PreState.DeniedWithRationale)
    w.setUp(CommonPermission.Camera, state)
    val shownBefore: Int = w.dialogsShown
    val before: PermissionStatus = w.controller.check(CommonPermission.Camera)
    val got: PermissionStatus = w.controller.request(CommonPermission.Camera)
    val batch: Map<Permission, PermissionStatus> = w.controller.request(listOf(CommonPermission.Camera))
    val t: MutableList<String> = mutableListOf("before:${before::class.simpleName}", "request:${got::class.simpleName}")
    t += "batch:${batch.getValue(CommonPermission.Camera)::class.simpleName}"
    if (state != PreState.DeniedWithRationale) {
        t += "sameAsCheck:${before == got}"
        if (w.dialogsShown >= 0) t += "dialogsShown:${w.dialogsShown - shownBefore}"
    }
    return t
}

fun assertTranscripts(expected: Map<String, List<String>>, actual: Map<String, List<String>>, who: String) {
    assertEquals(expected.keys, actual.keys)
    for ((name, lines) in expected) assertEquals(lines, actual.getValue(name), "$who: scenario $name")
}
