package io.github.jamal_wia.kmptoolkit.permission

import io.github.jamal_wia.kmptoolkit.permission.FidelityScenarios.runAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** What the scenarios must read like, written out by hand from the API reference, played on the fake. */
class FakeFidelityPinnedTest {

    @Test
    fun `the fake plays the scenarios as the API reference describes the real controllers`() = runTest {
        val scope: TestScope = this
        val got: Map<String, List<String>> = runAll { FakeWorld { scope.testScheduler.runCurrent() } }

        assertEquals(
            listOf("fresh:notGranted", "request:granted", "check:granted", "again:granted", "observed:notGranted", "observed:granted"),
            got.getValue("basic"),
        )
        assertEquals(
            listOf("keys:CAMERA, MICROPHONE", "CAMERA:granted", "MICROPHONE:notGranted", "after:granted,notGranted", "empty:0"),
            got.getValue("batch"),
        )
        assertEquals(
            listOf("whileUp:false,false", "after:granted,notGranted", "order:[r1, r2]"),
            got.getValue("serialized"),
        )
        assertEquals(listOf("open:true", "opened:1", "cannotOpen:false"), got.getValue("settings"))
        assertEquals(listOf("whileUp:false,false", "after:granted,granted"), got.getValue("decidedRequestWaitsBehindDialog"))
        assertEquals(listOf("observed:notGranted", "observed:granted"), got.getValue("observeDeduplicates"))
        assertEquals(listOf("first:granted", "queuedCancelledNeverAsked:notGranted"), got.getValue("cancelQueued"))
        assertEquals(
            listOf("observed:notGranted", "observed:granted", "check:granted"),
            got.getValue("settingsTrip"),
        )
    }

    @Test
    fun `the fake plays the device scenarios as the API reference describes the real controllers`() = runTest {
        val worlds: MutableList<FakeWorld> = mutableListOf()
        val got: Map<String, List<String>> = FidelityScenarios.runDeviceScenarios {
            FakeDeviceWorld(FakeWorld { testScheduler.runCurrent() }.also { worlds += it })
        }
        val off = "ServiceDisabled(service=Location, canOpenSettings=true, readsAsRefusal=false)"
        val moment = "ServiceDisabled(service=Location)"
        val explain = "AwaitingExplanation(moment=$moment, next=ServiceSettings)"

        assertEquals(
            listOf(
                "fresh:Available,Available",
                "locationOff:Available,$off",
                "grantedWhileOff:Available,$off",
                "statusWhileOff:granted",
                "noCamera:HardwareAbsent,Available",
                "back:Available,Available",
            ),
            got.getValue("availability"),
        )
        assertEquals(listOf("open:true", "opened:1", "cannotOpen:false"), got.getValue("serviceSettings"))
        assertEquals(
            listOf(
                "NotDetermined:SystemDialog",
                "Granted:None",
                "PermanentlyDenied:None",
                "Restricted:None",
                "Unavailable:None",
            ),
            got.getValue("surfaces"),
        )
        assertEquals(
            listOf(
                "start:$explain",
                "accept:AwaitingReturnFromSettings(trip=$moment)",
                "opened:1",
                "stillOff:NotGranted(reason=StillMissingAfterSettings(trip=$moment))",
                "on:Granted",
            ),
            got.getValue("serviceFlow"),
        )
        assertEquals(listOf("accept:NotGranted(reason=SettingsUnavailable)"), got.getValue("serviceSettingsCannotOpen"))
        assertEquals(listOf("end:NotGranted(reason=$moment)", "ignore:Granted"), got.getValue("serviceEnds"))
        assertEquals(listOf("start:NotGranted(reason=HardwareAbsent)"), got.getValue("cameraAbsentFlow"))
        assertEquals(
            listOf(
                "status:granted", "availability:Available", "surface:None", "request:granted", "flow:Granted",
                "status:granted", "availability:HardwareAbsent", "surface:None", "request:granted",
                "flow:NotGranted(reason=HardwareAbsent)",
            ),
            got.getValue("nfc"),
        )
        assertEquals(
            listOf("status:granted", "availability:Available", "flow:Granted"),
            got.getValue("notificationChannel"),
        )
        // The service journeys open the service's screen, never the app's page.
        assertEquals(emptyList(), worlds.flatMap { it.fake.openedSettings })
        assertEquals(setOf(DeviceService.Location), worlds.flatMap { it.fake.openedServiceSettings }.toSet())

        // Scripted as iOS reads it, the refusal while off is reported as the service even by the ignoring policy.
        val refused: Map<String, List<String>> = FidelityScenarios.runDeviceScenarios {
            FakeDeviceWorld(FakeWorld { testScheduler.runCurrent() }, refusedWhileOff = true)
        }
        assertEquals(
            got + mapOf(
                "availability" to got.getValue("availability").map {
                    if (it.startsWith("statusWhileOff")) {
                        "statusWhileOff:notGranted"
                    } else {
                        it.replace("readsAsRefusal=false", "readsAsRefusal=true")
                    }
                },
                "serviceEnds" to listOf(
                    "end:NotGranted(reason=$moment)",
                    "ignore:$explain",
                ),
            ),
            refused,
        )
    }

    @Test
    fun `the fake plays a switched off channel as the API reference describes it`() = runTest {
        val got: List<String> =
            FidelityScenarios.switchedChannel(FakeDeviceWorld(FakeWorld { testScheduler.runCurrent() }))

        val moment = "NotificationChannelDisabled(groupBlocked=false)"
        assertEquals(
            listOf(
                "status:granted",
                "availability:$moment",
                "Explain:AwaitingExplanation(moment=$moment, next=AppSettings)",
                "End:NotGranted(reason=$moment)",
                "Ignore:Granted",
            ),
            got.take(5),
        )
        assertEquals("availability:NotificationChannelDisabled(groupBlocked=true)", got[6])
        assertEquals("availability:Available", got[16])
    }

    @Test
    fun `an unscripted request that shows UI resolves to Granted as the testing docs say`() = runTest {
        val fake = io.github.jamal_wia.kmptoolkit.permission.testing.FakePermissionController()
        assertEquals(PermissionStatus.Granted, fake.request(CommonPermission.Camera))
        assertEquals(PermissionStatus.Granted, fake.check(CommonPermission.Camera))
    }

    @Test
    fun `a request the OS would not show returns at once even while requests are held`() = runTest {
        // "A request the OS would not show is not shown here either": the hold is the system UI being up, and a decided
        // permission has none. (The KDoc of holdRequests says every request suspends; the more specific rule wins.)
        val fake = io.github.jamal_wia.kmptoolkit.permission.testing.FakePermissionController()
        fake.setStatus(CommonPermission.Camera, PermissionStatus.Granted)
        fake.setStatus(CommonPermission.Microphone, PermissionStatus.PermanentlyDenied)
        fake.holdRequests = true

        assertEquals(PermissionStatus.Granted, fake.request(CommonPermission.Camera))
        assertEquals(PermissionStatus.PermanentlyDenied, fake.request(CommonPermission.Microphone))
        assertEquals<Map<Permission, PermissionStatus>>(
            mapOf(CommonPermission.Camera to PermissionStatus.Granted, CommonPermission.Microphone to PermissionStatus.PermanentlyDenied),
            fake.request(listOf(CommonPermission.Camera, CommonPermission.Microphone)),
        )
    }
}
