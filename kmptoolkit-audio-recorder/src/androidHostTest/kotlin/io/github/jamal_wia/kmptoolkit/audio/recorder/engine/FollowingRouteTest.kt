@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.BluetoothCallMode
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetSwitching
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction
import io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.RouteBluetooth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val DOWN = LinkState(routed = false, scoConnected = false)
private val UP = LinkState(routed = true, scoConnected = true)

class FollowingRouteTest {

    private val log = CallLog()
    private val bluetooth = FakeBluetooth(log)
    private val catalog = FakeCatalog(BUILT_IN)
    private val events: MutableList<EngineEvent> = mutableListOf()
    private val record = FakeRecord(RecordSpec(48_000, 1, PcmEncoding.FLOAT32, 6, null), 0, log)

    /** What the recording's wish for a built-in output was told about Bluetooth. */
    private val wished: MutableList<RouteBluetooth> = mutableListOf()
    private val wish: RouteWish = object : RouteWish {
        override val refused: Boolean = false

        override fun bluetooth(use: RouteBluetooth) {
            if (wished.lastOrNull() != use) wished.add(use)
        }

        override fun close() = Unit
    }

    private fun TestScope.routing(sdk: Int = 34) =
        AndroidRouting(sdk, catalog, bluetooth, StandardTestDispatcher(testScheduler))

    private suspend fun TestScope.follow(
        selection: InputSelection = InputSelection.ConnectedHeadset(),
        sdk: Int = 34,
    ): MicrophoneRoute = routing(sdk).open(selection, InterruptionAction.CONTINUE, wish).also {
        it.bind(record) { event -> events.add(event) }
        it.actualInput(record)
    }

    private fun TestScope.plug(vararg devices: PlatformDevice) {
        catalog.present.addAll(devices)
        bluetooth.offered = bluetooth.offered + devices.filter { it == SCO || it == BLE }
        catalog.changed()
        runCurrent()
    }

    private fun TestScope.unplug(vararg devices: PlatformDevice) {
        catalog.present.removeAll(devices.toList())
        bluetooth.offered = bluetooth.offered - devices.toSet()
        catalog.changed()
        runCurrent()
    }

    private fun TestScope.link(state: LinkState) {
        bluetooth.link.value = state
        runCurrent()
    }

    /** What was asked of Bluetooth; the fake record logs its own calls too. */
    private fun held(): List<String> = log.calls.filter { it.startsWith("communication") || it.startsWith("sco") }

    private fun kinds(): List<InputKind> =
        events.map { (it as EngineEvent.InputChanged).input.kind }

    @Test
    fun `no headset records from the phone and is not an error`() = runTest {
        follow()

        assertEquals(BUILT_IN.id, record.preferred)
        assertEquals(Support.Supported, routing().support(InputSelection.ConnectedHeadset()))
        assertTrue(events.isEmpty())
        assertTrue(held().isEmpty())
    }

    @Test
    fun `cables arrive and leave and losing one is no device loss`() = runTest {
        follow()

        plug(USB_HEADSET)
        assertEquals(USB_HEADSET.id, record.preferred)
        plug(WIRED)
        assertEquals(WIRED.id, record.preferred)
        unplug(WIRED)
        assertEquals(USB_HEADSET.id, record.preferred)
        unplug(USB_HEADSET)
        assertEquals(BUILT_IN.id, record.preferred)

        assertEquals(listOf(InputKind.USB, InputKind.WIRED_HEADSET, InputKind.USB, InputKind.BUILT_IN), kinds())
    }

    @Test
    fun `a headset connected before prepare or before the record is bound is taken`() = runTest {
        catalog.present.add(WIRED)
        val route = routing().open(InputSelection.ConnectedHeadset(), InterruptionAction.CONTINUE)

        unplug(WIRED)
        plug(USB_HEADSET)
        route.bind(record) { events.add(it) }

        assertEquals(USB_HEADSET.id, record.preferred)
        assertEquals(InputKind.USB, route.actualInput(record).kind)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `the phone records until the bluetooth link is up and after the headset leaves`() = runTest {
        bluetooth.link.value = DOWN
        follow()

        plug(SCO)
        assertEquals(BUILT_IN.id, record.preferred)
        link(LinkState(routed = true, scoConnected = false))
        assertEquals(BUILT_IN.id, record.preferred)
        link(UP)

        assertEquals(SCO.id, record.preferred)
        assertEquals(listOf(InputKind.BLUETOOTH_SCO), kinds())
        unplug(SCO)
        assertEquals(BUILT_IN.id, record.preferred)
        assertEquals(listOf("communication(4)", "communication(4).close"), held())
    }

    @Test
    fun `a bluetooth headset connected at prepare does not delay it`() = runTest {
        bluetooth.link.value = DOWN
        catalog.present.add(SCO)
        bluetooth.offered = listOf(SCO)

        follow()

        assertEquals(0, testScheduler.currentTime)
        assertEquals(BUILT_IN.id, record.preferred)
    }

    @Test
    fun `a cable takes over from bluetooth and gives it back`() = runTest {
        follow()
        plug(SCO)
        assertEquals(SCO.id, record.preferred)

        plug(WIRED)
        assertEquals(WIRED.id, record.preferred)
        assertEquals("communication(4).close", held().last())
        unplug(WIRED)

        assertEquals(SCO.id, record.preferred)
        assertEquals(listOf("communication(4)", "communication(4).close", "communication(4)"), held())
    }

    @Test
    fun `a bluetooth headset removed while its link comes up is let go and a late report is ignored`() = runTest {
        bluetooth.link.value = DOWN
        follow()
        plug(SCO)

        unplug(SCO)
        link(UP)
        advanceTimeBy(10_000)

        assertEquals(BUILT_IN.id, record.preferred)
        assertEquals(listOf("communication(4)", "communication(4).close"), held())
        assertTrue(events.isEmpty())
    }

    @Test
    fun `a second headset during the link replaces the first`() = runTest {
        bluetooth.link.value = DOWN
        follow()

        plug(SCO)
        plug(BLE)
        link(LinkState(routed = true, scoConnected = false))

        assertEquals(BLE.id, record.preferred)
        assertEquals(listOf("communication(4)", "communication(5)", "communication(4).close"), held())
    }

    @Test
    fun `a cable during the link wins and the link is let go`() = runTest {
        bluetooth.link.value = DOWN
        follow()
        plug(SCO)

        plug(WIRED)
        link(UP)

        assertEquals(WIRED.id, record.preferred)
        assertEquals("communication(4).close", held().last())
        assertEquals(listOf(InputKind.WIRED_HEADSET), kinds())
    }

    @Test
    fun `a link that never comes up is given up and tried again when the headset returns`() = runTest {
        bluetooth.link.value = DOWN
        follow()
        plug(SCO)

        advanceTimeBy(4_001)
        assertEquals("communication(4).close", held().last())
        assertEquals(BUILT_IN.id, record.preferred)
        catalog.changed()
        runCurrent()
        assertEquals(2, held().size)

        unplug(SCO)
        bluetooth.link.value = UP
        plug(SCO)
        assertEquals(SCO.id, record.preferred)
    }

    @Test
    fun `a refused request changes nothing and is tried again after a pause`() = runTest {
        bluetooth.refuses = true
        val route = follow()
        plug(SCO)
        assertEquals(BUILT_IN.id, record.preferred)

        bluetooth.refuses = false
        route.resumed()
        runCurrent()

        assertEquals(SCO.id, record.preferred)
    }

    @Test
    fun `bluetooth first records from the cable until the link is up`() = runTest {
        bluetooth.link.value = DOWN
        catalog.present.add(WIRED)
        follow(InputSelection.ConnectedHeadset(listOf(HeadsetKind.BLUETOOTH, HeadsetKind.WIRED)))

        plug(SCO)
        assertEquals(WIRED.id, record.preferred)
        link(UP)
        assertEquals(SCO.id, record.preferred)
        unplug(SCO)

        assertEquals(WIRED.id, record.preferred)
    }

    @Test
    fun `a lower kind does not take over and a kind not listed is never picked`() = runTest {
        follow(InputSelection.ConnectedHeadset(listOf(HeadsetKind.USB, HeadsetKind.WIRED)))
        plug(SCO)
        assertEquals(BUILT_IN.id, record.preferred)
        plug(USB_HEADSET)
        plug(WIRED)

        assertEquals(USB_HEADSET.id, record.preferred)
        assertTrue(held().isEmpty())
    }

    @Test
    fun `close while the link comes up leaves nothing behind`() = runTest {
        bluetooth.link.value = DOWN
        val route = follow()
        plug(SCO)

        route.close()
        route.close()
        link(UP)
        advanceTimeBy(10_000)
        plug(WIRED)

        assertEquals(listOf("communication(4)", "communication(4).close"), held())
        assertTrue(catalog.observers.isEmpty())
        assertNull(record.routing)
        assertEquals(BUILT_IN.id, record.preferred)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `below api 31 the sco link is started and stopped with the headset`() = runTest {
        follow(sdk = 30)

        plug(SCO)
        assertEquals(BUILT_IN.id, record.preferred)
        bluetooth.sco.value = true
        runCurrent()
        assertEquals(SCO.id, record.preferred)
        unplug(SCO)

        assertEquals(listOf("sco.start", "sco.stop"), held())
    }

    @Test
    fun `a releasing pause follows the headsets and reports on resume`() = runTest {
        val harness = CaptureHarness()
        val engine = harness.engine(routing = routing())
        catalog.present.add(WIRED)
        engine.open(
            EngineOpenSpec(
                request {
                    pause = PauseBehavior.RELEASE_INPUT
                    selection = InputSelection.ConnectedHeadset()
                },
                1,
            ),
            harness.sink,
        )
        engine.start()
        engine.pause()

        unplug(WIRED)
        engine.resume()

        assertEquals(BUILT_IN.id, harness.records.built.last().preferred)
        val changed = harness.sink.events.last().second as EngineEvent.InputChanged
        assertEquals(InputKind.BUILT_IN, changed.input.kind)
        engine.close()
        assertTrue(catalog.observers.isEmpty())
    }

    @Test
    fun `a cancelled prepare gives the link back`() = runTest {
        bluetooth.link.value = DOWN
        bluetooth.offered = listOf(SCO)
        catalog.present.clear()
        catalog.present.add(SCO)
        val harness = CaptureHarness()
        val engine = harness.engine(routing = routing())
        val opening = async {
            engine.open(EngineOpenSpec(request { selection = InputSelection.ConnectedHeadset() }, 1), harness.sink)
        }
        runCurrent()

        opening.cancel()
        runCurrent()

        assertEquals("communication(4).close", held().last { it.startsWith("communication") })
        assertTrue(catalog.observers.isEmpty())
    }

    @Test
    fun `a link that stays down is given up for the phone after the wait`() = runTest {
        follow()
        plug(SCO)
        assertEquals(SCO.id, record.preferred)

        link(LinkState(routed = true, scoConnected = false))
        assertEquals(BUILT_IN.id, record.preferred)
        assertEquals("communication(4)", held().last())
        advanceTimeBy(4_001)

        assertEquals(listOf(InputKind.BLUETOOTH_SCO, InputKind.BUILT_IN), kinds())
        assertEquals("communication(4).close", held().last())
        link(UP)
        assertEquals(BUILT_IN.id, record.preferred)
    }

    @Test
    fun `a link that comes back within the wait keeps its headset`() = runTest {
        follow()
        plug(SCO)

        for (drop in listOf(LinkState(routed = true, scoConnected = false), LinkState(routed = false, scoConnected = true))) {
            link(drop)
            assertEquals(BUILT_IN.id, record.preferred)
            advanceTimeBy(1_000)
            link(UP)
            assertEquals(SCO.id, record.preferred)
        }
        advanceTimeBy(10_000)

        assertEquals(listOf("communication(4)"), held())
    }

    @Test
    fun `an le headset that loses the communication device and an sco link that stays down are given up`() = runTest {
        val route = follow()
        plug(BLE)
        link(LinkState(routed = false, scoConnected = false))
        assertEquals(BUILT_IN.id, record.preferred)
        advanceTimeBy(4_001)
        assertEquals("communication(5).close", held().last())
        route.close()

        record.preferred = null
        unplug(BLE)
        follow(sdk = 30)
        plug(SCO)
        bluetooth.sco.value = true
        runCurrent()
        assertEquals(SCO.id, record.preferred)
        bluetooth.sco.value = false
        runCurrent()
        assertEquals(BUILT_IN.id, record.preferred)
        advanceTimeBy(4_001)

        assertEquals("sco.stop", held().last())
    }

    @Test
    fun `a routed classic headset without a call link is not taken`() = runTest {
        bluetooth.link.value = LinkState(routed = true, scoConnected = false)
        follow()
        plug(SCO)

        advanceTimeBy(4_001)

        assertEquals(BUILT_IN.id, record.preferred)
        assertEquals("communication(4).close", held().last())
    }

    @Test
    fun `a call that ends lets a given up headset be tried again`() = runTest {
        val route = follow()
        plug(SCO)
        link(DOWN)
        advanceTimeBy(4_001)
        assertEquals(BUILT_IN.id, record.preferred)

        bluetooth.link.value = UP
        route.unsilenced()
        runCurrent()

        assertEquals(SCO.id, record.preferred)
    }

    @Test
    fun `the next headset is asked for before the last is let go`() = runTest {
        follow()
        plug(SCO)

        plug(BLE)

        assertEquals(listOf("communication(4)", "communication(5)", "communication(4).close"), held())
    }

    @Test
    fun `the wish for the built-in output avoids bluetooth unless a headset is held`() = runTest {
        bluetooth.link.value = DOWN
        follow()
        assertEquals(listOf(RouteBluetooth.AVOID), wished)
        plug(SCO)
        assertEquals(RouteBluetooth.HELD, wished.last())

        advanceTimeBy(4_001)

        assertEquals(listOf(RouteBluetooth.AVOID, RouteBluetooth.HELD, RouteBluetooth.AVOID), wished)
    }

    @Test
    fun `a selection without bluetooth never holds it`() = runTest {
        follow(InputSelection.ConnectedHeadset(listOf(HeadsetKind.WIRED, HeadsetKind.USB)))

        plug(SCO)
        plug(BLE)

        assertEquals(listOf(RouteBluetooth.AVOID), wished)
        assertTrue(held().isEmpty())
    }

    @Test
    fun `a stopped recording follows nothing and holds nothing`() = runTest {
        val harness = CaptureHarness()
        val engine = harness.engine(routing = routing())
        engine.open(EngineOpenSpec(request { selection = InputSelection.ConnectedHeadset() }, 1), harness.sink)
        engine.start()

        engine.stop()
        plug(SCO)

        assertTrue(held().isEmpty())
        assertTrue(catalog.observers.isEmpty())
        engine.close()
    }

    @Test
    fun `pause and release while the link comes up leave nothing behind`() = runTest {
        bluetooth.link.value = DOWN
        for (behaviour in PauseBehavior.entries) {
            log.calls.clear()
            val harness = CaptureHarness()
            val engine = harness.engine(routing = routing())
            engine.open(
                EngineOpenSpec(
                    request {
                        pause = behaviour
                        selection = InputSelection.ConnectedHeadset()
                    },
                    1,
                ),
                harness.sink,
            )
            engine.start()
            plug(SCO)

            engine.pause()
            engine.close()
            link(UP)

            assertEquals(listOf("communication(4)", "communication(4).close"), held(), "$behaviour")
            assertTrue(catalog.observers.isEmpty())
            unplug(SCO)
            bluetooth.link.value = DOWN
        }
    }

    @Test
    fun `a link that comes up too late is asked for again and then used`() = runTest {
        bluetooth.link.value = DOWN
        follow()
        plug(SCO)
        advanceTimeBy(4_001)
        assertEquals(BUILT_IN.id, record.preferred)

        bluetooth.link.value = UP
        advanceTimeBy(9_000)
        assertEquals(listOf("communication(4)", "communication(4).close"), held())
        advanceTimeBy(1_001)

        assertEquals(SCO.id, record.preferred)
        assertEquals(listOf("communication(4)", "communication(4).close", "communication(4)"), held())
    }

    @Test
    fun `a link that never comes up is asked for twice more and then left alone`() = runTest {
        bluetooth.link.value = DOWN
        follow()
        plug(SCO)

        advanceTimeBy(600_000)
        catalog.changed()
        runCurrent()

        assertEquals(3, held().count { it == "communication(4)" })
        assertEquals("communication(4).close", held().last())
        assertEquals(BUILT_IN.id, record.preferred)
    }

    @Test
    fun `a link that was up and is given up is not asked for again`() = runTest {
        follow()
        plug(SCO)
        link(DOWN)

        advanceTimeBy(600_000)

        assertEquals(listOf("communication(4)", "communication(4).close"), held())
    }

    @Test
    fun `a waiting retry ends with its headset and with the recording`() = runTest {
        bluetooth.link.value = DOWN
        val route = follow()
        plug(SCO)
        advanceTimeBy(4_001)

        unplug(SCO)
        advanceTimeBy(60_000)
        assertEquals(2, held().size)
        plug(SCO)
        advanceTimeBy(4_001)
        route.close()
        advanceTimeBy(60_000)

        assertEquals(4, held().size)
    }

    @Test
    fun `a followed headset is taken without the call mode where asked`() = runTest {
        follow(InputSelection.ConnectedHeadset(callMode = BluetoothCallMode.AVOID))

        plug(SCO)

        assertEquals(SCO.id, record.preferred)
        assertEquals(listOf(false), bluetooth.modes)
    }

    @Test
    fun `a retry never takes the route from another headset that records`() = runTest {
        bluetooth.links[BLE.id] = MutableStateFlow(DOWN)
        follow()
        plug(BLE, SCO)
        advanceTimeBy(4_001)
        assertEquals(SCO.id, record.preferred)

        advanceTimeBy(600_000)

        assertEquals(SCO.id, record.preferred)
        assertEquals(listOf("communication(5)", "communication(5).close", "communication(4)"), held())
        // The one that waits is asked for once the other is gone.
        unplug(SCO)
        assertEquals("communication(5)", held().last { !it.endsWith(".close") })
    }

    @Test
    fun `nothing is retried while the input is silenced`() = runTest {
        bluetooth.link.value = DOWN
        val route = follow()
        plug(SCO)
        advanceTimeBy(4_001)

        route.silenced()
        advanceTimeBy(600_000)
        assertEquals(2, held().size)
        bluetooth.link.value = UP
        route.unsilenced()
        runCurrent()

        assertEquals(SCO.id, record.preferred)
    }

    @Test
    fun `nothing is retried while the recording is paused`() = runTest {
        bluetooth.link.value = DOWN
        val route = follow()
        plug(SCO)
        advanceTimeBy(4_001)

        route.paused()
        route.unbind()
        advanceTimeBy(600_000)
        assertEquals(2, held().size)
        bluetooth.link.value = UP
        route.resumed()
        runCurrent()

        assertEquals("communication(4)", held().last())
    }

    @Test
    fun `a retry that fell into a pause that kept the input is made when it ends`() = runTest {
        bluetooth.link.value = DOWN
        val route = follow()
        plug(SCO)
        advanceTimeBy(4_001)

        route.paused()
        advanceTimeBy(60_000)
        assertEquals(2, held().size)
        bluetooth.link.value = UP
        route.unpaused()
        runCurrent()

        assertEquals(SCO.id, record.preferred)
    }

    @Test
    fun `the engine tells the route of a silencing and of a pause`() = runTest {
        bluetooth.link.value = DOWN
        catalog.present.add(SCO)
        bluetooth.offered = listOf(SCO)
        for (cut in listOf("silence", "pause")) {
            log.calls.clear()
            val harness = CaptureHarness()
            val engine = harness.engine(routing = routing())
            engine.open(
                EngineOpenSpec(
                    request {
                        pause = PauseBehavior.KEEP_INPUT
                        selection = InputSelection.ConnectedHeadset()
                    },
                    1,
                ),
                harness.sink,
            )
            engine.start()
            advanceTimeBy(4_001)

            if (cut == "pause") engine.pause() else checkNotNull(harness.records.built.single().silence)(true)
            advanceTimeBy(600_000)

            assertEquals(listOf("communication(4)", "communication(4).close"), held(), cut)
            engine.close()
        }
    }

    @Test
    fun `a silencing that ends while start reads it leaves nothing held back`() = runTest {
        bluetooth.link.value = DOWN
        catalog.present.add(SCO)
        bluetooth.offered = listOf(SCO)
        val harness = CaptureHarness()
        val engine = harness.engine(routing = routing())
        engine.open(EngineOpenSpec(request { selection = InputSelection.ConnectedHeadset() }, 1), harness.sink)
        val built: FakeRecord = harness.records.built.single()
        built.silenced = true
        built.afterSilencedRead = {
            built.silenced = false
            checkNotNull(built.silence)(false)
        }

        engine.start()
        advanceTimeBy(20_000)

        assertEquals(2, held().count { it == "communication(4)" })
        assertEquals(
            EngineEvent.Silenced(false),
            harness.sink.events.map { it.second }.last { it is EngineEvent.Silenced },
        )
        engine.close()
    }

    @Test
    fun `staying takes a slow link on a retry while a cable stands in for it`() = runTest {
        bluetooth.link.value = DOWN
        catalog.present.addAll(listOf(WIRED, SCO))
        bluetooth.offered = listOf(SCO)
        follow(staying(HeadsetKind.BLUETOOTH, HeadsetKind.WIRED))
        advanceTimeBy(4_001)
        assertEquals(WIRED.id, record.preferred)

        bluetooth.link.value = UP
        advanceTimeBy(10_001)

        assertEquals(SCO.id, record.preferred)
    }

    @Test
    fun `staying keeps the cable once the slow link is given up for good`() = runTest {
        bluetooth.link.value = DOWN
        catalog.present.addAll(listOf(WIRED, SCO))
        bluetooth.offered = listOf(SCO)
        follow(staying(HeadsetKind.BLUETOOTH, HeadsetKind.WIRED))

        advanceTimeBy(600_000)
        catalog.changed()
        runCurrent()

        assertEquals(WIRED.id, record.preferred)
        assertEquals(3, held().count { it == "communication(4)" })
        assertEquals("communication(4).close", held().last())
    }

    private fun staying(vararg priority: HeadsetKind = arrayOf(HeadsetKind.WIRED, HeadsetKind.BLUETOOTH)) =
        InputSelection.ConnectedHeadset(priority.toList(), switching = HeadsetSwitching.STAY_WITH_CURRENT)

    @Test
    fun `staying keeps a recording bluetooth headset when a higher kind or an le one arrives`() = runTest {
        follow(staying())
        plug(SCO)
        assertEquals(SCO.id, record.preferred)

        plug(WIRED)
        plug(BLE)

        assertEquals(SCO.id, record.preferred)
        assertEquals(listOf("communication(4)"), held())
        unplug(SCO)
        assertEquals(WIRED.id, record.preferred)
    }

    @Test
    fun `staying keeps a recording cable and asks for no bluetooth link beside it`() = runTest {
        follow(staying(HeadsetKind.BLUETOOTH, HeadsetKind.WIRED, HeadsetKind.USB))
        plug(USB_HEADSET)

        plug(WIRED)
        plug(SCO)

        assertEquals(USB_HEADSET.id, record.preferred)
        assertTrue(held().isEmpty())
        unplug(USB_HEADSET)
        assertEquals(SCO.id, record.preferred)
    }

    @Test
    fun `staying lets a headset that arrives take over from the phone`() = runTest {
        follow(staying())

        plug(WIRED)

        assertEquals(WIRED.id, record.preferred)
    }

    @Test
    fun `staying still takes the headset whose link was coming up when a cable stands in`() = runTest {
        bluetooth.link.value = DOWN
        catalog.present.addAll(listOf(WIRED, SCO))
        bluetooth.offered = listOf(SCO)
        follow(staying(HeadsetKind.BLUETOOTH, HeadsetKind.WIRED))
        assertEquals(WIRED.id, record.preferred)

        link(UP)

        assertEquals(SCO.id, record.preferred)
    }

    @Test
    fun `staying waits a dropped link out and then stays with what took over`() = runTest {
        follow(staying(HeadsetKind.BLUETOOTH, HeadsetKind.WIRED))
        plug(SCO)
        plug(WIRED)
        assertEquals(SCO.id, record.preferred)

        link(DOWN)
        assertEquals(WIRED.id, record.preferred)
        link(UP)
        assertEquals(SCO.id, record.preferred)
        link(DOWN)
        advanceTimeBy(4_001)
        bluetooth.link.value = UP
        plug(BLE)

        assertEquals(WIRED.id, record.preferred)
    }

    @Test
    fun `only the end of a silencing tries a given up headset again`() = runTest {
        bluetooth.link.value = DOWN
        catalog.present.add(SCO)
        bluetooth.offered = listOf(SCO)
        val harness = CaptureHarness()
        val engine = harness.engine(routing = routing())
        engine.open(EngineOpenSpec(request { selection = InputSelection.ConnectedHeadset() }, 1), harness.sink)
        engine.start()
        advanceTimeBy(4_001)
        val silence: (Boolean) -> Unit = checkNotNull(harness.records.built.single().silence)

        // Every configuration change of the record says "not silenced", also the reroute a given up link causes.
        repeat(3) { silence(false) }
        runCurrent()
        assertEquals(listOf("communication(4)", "communication(4).close"), held())

        silence(true)
        silence(false)
        silence(false)
        runCurrent()

        assertEquals(listOf("communication(4)", "communication(4).close", "communication(4)"), held())
        engine.close()
    }
}
