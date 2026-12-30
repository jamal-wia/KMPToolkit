@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.BluetoothCallMode
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceLossPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.CommunicationDeviceRefusal
import io.github.jamal_wia.kmptoolkit.core.audio.CommunicationDeviceRefusedException
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

internal fun device(id: Int, type: Int): PlatformDevice =
    PlatformDevice(id, type, name = "d$id", isSource = true, isSink = false)

internal val BUILT_IN = device(1, AudioDeviceInfo.TYPE_BUILTIN_MIC)
internal val WIRED = device(2, AudioDeviceInfo.TYPE_WIRED_HEADSET)
internal val USB_HEADSET = device(3, AudioDeviceInfo.TYPE_USB_HEADSET)
internal val SCO = device(4, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
internal val BLE = device(5, AudioDeviceInfo.TYPE_BLE_HEADSET)

internal class FakeCatalog(vararg present: PlatformDevice) : DeviceCatalog {
    val present: MutableList<PlatformDevice> = present.toMutableList()
    var observers: MutableList<() -> Unit> = mutableListOf()

    override fun inputs(): List<PlatformDevice> = present.toList()

    override fun outputs(): List<PlatformDevice> = emptyList()

    override fun observe(onChange: () -> Unit): AutoCloseable {
        observers.add(onChange)
        return AutoCloseable { observers.remove(onChange) }
    }

    fun changed() = observers.toList().forEach { it() }
}

internal class FakeBluetooth(private val log: CallLog) : BluetoothPort {
    var offered: List<PlatformDevice> = emptyList()
    var refuses: Boolean = false
    val sco = MutableStateFlow(false)

    /** What a communication request reports from the start; up at once unless a test says otherwise. */
    val link = MutableStateFlow(LinkState(routed = true, scoConnected = true))

    override fun communicationDevices(): List<PlatformDevice> = offered

    /** Whether each request asked for the communication mode too. */
    val modes: MutableList<Boolean> = mutableListOf()

    /** A link of its own for a device that must not share [link]. */
    val links: MutableMap<Int, MutableStateFlow<LinkState>> = mutableMapOf()

    override fun request(deviceId: Int, holdMode: Boolean): CommunicationLink {
        if (refuses) throw CommunicationDeviceRefusedException(CommunicationDeviceRefusal.REFUSED)
        modes.add(holdMode)
        log.add("communication($deviceId)")
        return object : CommunicationLink {
            override val state: StateFlow<LinkState> = links[deviceId] ?: link

            override fun reassert() = log.add("communication($deviceId).reassert")

            override fun close() = log.add("communication($deviceId).close")
        }
    }

    override fun startSco(holdMode: Boolean): ScoLink {
        modes.add(holdMode)
        log.add("sco.start")
        return object : ScoLink {
            override val connected: StateFlow<Boolean> = sco

            override fun reassert() = log.add("sco.reassert")

            override fun close() = log.add("sco.stop")
        }
    }
}

class AndroidRoutingTest {

    private val log = CallLog()
    private val bluetooth = FakeBluetooth(log)
    private val events: MutableList<EngineEvent> = mutableListOf()
    private val record = FakeRecord(RecordSpec(48_000, 1, PcmEncoding.FLOAT32, 6, null), 0, log)

    private fun routing(catalog: DeviceCatalog, sdk: Int = 34) = AndroidRouting(sdk, catalog, bluetooth)

    private suspend fun open(
        catalog: FakeCatalog,
        selection: InputSelection,
        onLoss: InterruptionAction = InterruptionAction.CONTINUE,
        sdk: Int = 34,
    ): MicrophoneRoute = routing(catalog, sdk).open(selection, onLoss).also { it.bind(record) { e -> events.add(e) } }

    private suspend fun refused(block: suspend () -> Unit): RecorderError.InputUnavailable {
        val error = try {
            block()
            null
        } catch (refused: CaptureRefusedException) {
            refused.error
        }
        return assertIs<RecorderError.InputUnavailable>(error)
    }

    @Test
    fun `preferred wired pins the headset before usb and nothing when neither is there`() = runTest {
        open(FakeCatalog(BUILT_IN, USB_HEADSET, WIRED), InputSelection.PreferWired)
        assertEquals(WIRED.id, record.preferred)
        open(FakeCatalog(BUILT_IN, USB_HEADSET), InputSelection.PreferWired)
        assertEquals(USB_HEADSET.id, record.preferred)
        record.preferred = null
        open(FakeCatalog(BUILT_IN), InputSelection.PreferWired)
        assertNull(record.preferred)
    }

    @Test
    fun `an absent device is refused`() = runTest {
        val catalog = FakeCatalog(BUILT_IN)

        val gone = refused { open(catalog, InputSelection.Device(deviceIdOf(99))) }

        assertNull(gone.reason)
        assertIs<Support.No>(routing(catalog).support(InputSelection.Device(deviceIdOf(99))))
        assertEquals(Support.Supported, routing(catalog).support(InputSelection.BuiltIn))
        assertTrue(catalog.observers.isEmpty())
    }

    @Test
    fun `a removed device is left to the system or ends the input`() = runTest {
        val followed = FakeCatalog(BUILT_IN, WIRED)
        val route = open(followed, InputSelection.Device(deviceIdOf(WIRED.id)))
        route.actualInput(record)
        record.routed = BUILT_IN.id
        followed.present.remove(WIRED)
        followed.changed()

        assertNull(record.preferred)
        assertEquals(InputKind.BUILT_IN, assertIs<EngineEvent.InputChanged>(events.single()).input.kind)

        events.clear()
        val stopping = FakeCatalog(BUILT_IN, WIRED)
        open(stopping, InputSelection.Device(deviceIdOf(WIRED.id)), InterruptionAction.STOP)
        stopping.present.remove(WIRED)
        stopping.changed()
        stopping.changed()

        assertEquals(listOf<EngineEvent>(EngineEvent.DeviceLost), events)
    }

    @Test
    fun `a device lost while the input is released is reported when the next record is bound`() = runTest {
        val catalog = FakeCatalog(BUILT_IN, WIRED)
        val route = open(catalog, InputSelection.Device(deviceIdOf(WIRED.id)), InterruptionAction.STOP)

        route.unbind()
        catalog.present.remove(WIRED)
        catalog.changed()
        assertTrue(events.isEmpty())
        route.bind(record) { events.add(it) }

        assertEquals(listOf<EngineEvent>(EngineEvent.DeviceLost), events)
    }

    @Test
    fun `a pinned device the platform refuses at bind is lost under the policy`() = runTest {
        record.refusesPreferred = true
        val stopping = FakeCatalog(BUILT_IN, WIRED)

        open(stopping, InputSelection.Device(deviceIdOf(WIRED.id)), InterruptionAction.STOP)

        assertEquals(listOf<EngineEvent>(EngineEvent.DeviceLost), events)
        events.clear()
        open(FakeCatalog(BUILT_IN, WIRED), InputSelection.Device(deviceIdOf(WIRED.id)))
        assertTrue(events.isEmpty())
        assertNull(record.preferred)
    }

    @Test
    fun `a pinned device removed during a releasing pause ends the recording on resume`() = runTest {
        val catalog = FakeCatalog(BUILT_IN, WIRED)
        val harness = CaptureHarness()
        val engine = harness.engine(routing = routing(catalog))
        engine.open(
            EngineOpenSpec(
                request {
                    deviceLoss = DeviceLossPolicy.STOP
                    this.selection = InputSelection.Device(deviceIdOf(WIRED.id))
                },
                1,
            ),
            harness.sink,
        )
        engine.start()

        engine.pause()
        catalog.present.remove(WIRED)
        catalog.changed()
        engine.resume()

        assertEquals(listOf<Pair<Int, EngineEvent>>(0 to EngineEvent.DeviceLost), harness.sink.events)
    }

    @Test
    fun `the device rate the platform names only after the start is reported`() = runTest {
        val harness = CaptureHarness()
        harness.records.onBuild = { it.routed = BUILT_IN.id }
        val engine = harness.engine(routing = routing(FakeCatalog(BUILT_IN)))
        engine.open(EngineOpenSpec(request(), 1), harness.sink)
        harness.records.built.single().deviceSampleRate = 44_100

        engine.start()

        val changed = assertIs<EngineEvent.InputChanged>(harness.sink.events.single().second)
        assertEquals(44_100, changed.input.sampleRate)
        assertEquals(InputKind.BUILT_IN, changed.input.kind)
    }

    @Test
    fun `a wired microphone that arrives is taken up`() = runTest {
        val catalog = FakeCatalog(BUILT_IN)
        open(catalog, InputSelection.PreferWired)

        catalog.present.add(WIRED)
        catalog.changed()

        assertEquals(WIRED.id, record.preferred)
        assertEquals(InputKind.WIRED_HEADSET, assertIs<EngineEvent.InputChanged>(events.single()).input.kind)
    }

    @Test
    fun `an unnamed route is waited for half a second and reported when it comes`() = runTest {
        val catalog = FakeCatalog(BUILT_IN)
        val route = open(catalog, InputSelection.SystemDefault)

        val input = route.actualInput(record)

        assertEquals(500, currentTime)
        assertEquals(InputKind.OTHER, input.kind)
        record.routed = BUILT_IN.id
        record.routing!!.invoke()
        record.routing!!.invoke()
        assertEquals(InputKind.BUILT_IN, assertIs<EngineEvent.InputChanged>(events.single()).input.kind)
    }

    @Test
    fun `inputs that are no microphone are told apart`() {
        val telephony = device(7, AudioDeviceInfo.TYPE_TELEPHONY)
        val radio = device(8, AudioDeviceInfo.TYPE_FM_TUNER)
        val loopback = device(9, AudioDeviceInfo.TYPE_REMOTE_SUBMIX)

        assertEquals(listOf(false, false, false), listOf(telephony, radio, loopback).map { it.isMicrophone })
        assertEquals(listOf(true, true, true), listOf(BUILT_IN, SCO, USB_HEADSET).map { it.isMicrophone })
    }

    @Test
    fun `built-in takes the bottom microphone and names positions`() = runTest {
        val back = PlatformDevice(10, AudioDeviceInfo.TYPE_BUILTIN_MIC, "Phone", true, false, address = "back")
        val bottom = PlatformDevice(11, AudioDeviceInfo.TYPE_BUILTIN_MIC, "Phone", true, false, address = "bottom")

        open(FakeCatalog(back, bottom), InputSelection.BuiltIn)

        assertEquals(bottom.id, record.preferred)
        assertEquals("Phone (back)", back.toPublic().name)
    }

    @Test
    fun `bluetooth on api 31 requests the LE headset and pins its input`() = runTest {
        bluetooth.offered = listOf(SCO, BLE)
        val catalog = FakeCatalog(BUILT_IN, BLE)

        val route = open(catalog, InputSelection.BluetoothHeadset())

        assertEquals(BLE.id, record.preferred)
        assertEquals(InputKind.BLUETOOTH_LE, route.actualInput(record).kind)
        route.close()
        route.close()
        assertEquals(1, log.calls.count { it == "communication(5).close" })
        assertTrue(catalog.observers.isEmpty())
    }

    @Test
    fun `bluetooth without a headset or with a refused request is unavailable`() = runTest {
        val catalog = FakeCatalog(BUILT_IN)
        val none = refused { open(catalog, InputSelection.BluetoothHeadset()) }
        bluetooth.offered = listOf(SCO)
        bluetooth.refuses = true
        val refusedRequest = refused { open(catalog, InputSelection.BluetoothHeadset()) }

        assertEquals(UnsupportedCode.HARDWARE_ABSENT, none.reason?.code)
        assertEquals(UnsupportedCode.PLATFORM_CANNOT, refusedRequest.reason?.code)
    }

    @Test
    fun `bluetooth on api 31 waits until the classic headset is routed and its link is up`() = runTest {
        bluetooth.offered = listOf(SCO)
        bluetooth.link.value = LinkState(routed = false, scoConnected = false)
        val opening = async { open(FakeCatalog(BUILT_IN, SCO), InputSelection.BluetoothHeadset()) }
        runCurrent()

        bluetooth.link.value = LinkState(routed = true, scoConnected = false)
        runCurrent()
        assertTrue(opening.isActive)
        assertNull(record.preferred)

        bluetooth.link.value = LinkState(routed = true, scoConnected = true)
        opening.await()

        assertEquals(SCO.id, record.preferred)
        assertEquals(0, currentTime)
    }

    @Test
    fun `an api 31 headset whose link never comes up is refused after four seconds`() = runTest {
        bluetooth.offered = listOf(SCO)
        bluetooth.link.value = LinkState(routed = false, scoConnected = false)

        val error = refused { open(FakeCatalog(BUILT_IN, SCO), InputSelection.BluetoothHeadset()) }

        assertEquals(UnsupportedCode.HARDWARE_ABSENT, error.reason?.code)
        assertEquals(4_000, currentTime)
        assertEquals(listOf("communication(4)", "communication(4).close"), log.calls)
    }

    @Test
    fun `an LE headset needs no classic link and one missing signal does not lose bluetooth`() = runTest {
        bluetooth.offered = listOf(BLE)
        bluetooth.link.value = LinkState(routed = true, scoConnected = false)
        open(FakeCatalog(BUILT_IN, BLE), InputSelection.BluetoothHeadset()).close()
        assertEquals(0, currentTime)

        // A classic headset that is routed but never reports its link is used after the wait.
        bluetooth.offered = listOf(SCO)
        open(FakeCatalog(BUILT_IN, SCO), InputSelection.BluetoothHeadset())

        assertEquals(4_000, currentTime)
        assertEquals(SCO.id, record.preferred)
    }

    @Test
    fun `a bluetooth route asks for its mode again after a released pause`() = runTest {
        bluetooth.offered = listOf(BLE)
        val route = open(FakeCatalog(BUILT_IN, BLE), InputSelection.BluetoothHeadset())

        route.resumed()
        route.close()
        route.resumed()

        assertEquals(1, log.calls.count { it == "communication(5).reassert" })
    }

    @Test
    fun `bluetooth below api 31 waits for the sco link`() = runTest {
        val opening = async { open(FakeCatalog(BUILT_IN, SCO), InputSelection.BluetoothHeadset(), sdk = 30) }
        runCurrent()
        assertEquals(listOf("sco.start"), log.calls)

        bluetooth.sco.value = true
        val route = opening.await()

        assertEquals(SCO.id, record.preferred)
        route.close()
        assertEquals("sco.stop", log.calls.last())
    }

    @Test
    fun `an sco link that does not come up in four seconds is stopped`() = runTest {
        refused { open(FakeCatalog(BUILT_IN), InputSelection.BluetoothHeadset(), sdk = 30) }

        assertEquals(4_000, currentTime)
        assertEquals(listOf("sco.start", "sco.stop"), log.calls)
    }

    @Test
    fun `a headset takes the call mode unless the app asks to avoid it`() = runTest {
        bluetooth.offered = listOf(SCO)
        bluetooth.sco.value = true
        for (sdk in listOf(34, 30)) {
            bluetooth.modes.clear()
            open(FakeCatalog(BUILT_IN, SCO), InputSelection.BluetoothHeadset(), sdk = sdk).close()
            open(
                FakeCatalog(BUILT_IN, SCO),
                InputSelection.BluetoothHeadset(callMode = BluetoothCallMode.AVOID),
                sdk = sdk,
            ).close()

            assertEquals(listOf(true, false), bluetooth.modes, "api $sdk")
        }
    }

    @Test
    fun `a headset that does not come up without the call mode is refused like any other`() = runTest {
        bluetooth.offered = listOf(SCO)
        bluetooth.link.value = LinkState(routed = false, scoConnected = false)

        val error = refused {
            open(FakeCatalog(BUILT_IN, SCO), InputSelection.BluetoothHeadset(callMode = BluetoothCallMode.AVOID))
        }

        assertEquals(UnsupportedCode.HARDWARE_ABSENT, error.reason?.code)
        assertEquals("communication(4).close", log.calls.last())
    }

    @Test
    fun `a classic headset without the call mode is not up by being routed alone`() = runTest {
        bluetooth.offered = listOf(SCO)
        bluetooth.link.value = LinkState(routed = true, scoConnected = false)

        val error = refused {
            open(FakeCatalog(BUILT_IN, SCO), InputSelection.BluetoothHeadset(callMode = BluetoothCallMode.AVOID))
        }

        assertEquals(UnsupportedCode.HARDWARE_ABSENT, error.reason?.code)
        assertEquals("communication(4).close", log.calls.last())
    }

    @Test
    fun `built-in with bluetooth output never asks for a communication device`() = runTest {
        bluetooth.offered = listOf(SCO)

        open(FakeCatalog(BUILT_IN, SCO), InputSelection.BuiltInWithBluetoothOutput)

        assertEquals(BUILT_IN.id, record.preferred)
        assertTrue(log.calls.none { it.startsWith("communication") || it.startsWith("sco") })
    }
}
