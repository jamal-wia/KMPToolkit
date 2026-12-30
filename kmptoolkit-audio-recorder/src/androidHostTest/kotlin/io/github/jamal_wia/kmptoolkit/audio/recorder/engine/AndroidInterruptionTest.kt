@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputStart
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val LINK_DOWN = LinkState(routed = false, scoConnected = false)
private val LINK_UP = LinkState(routed = true, scoConnected = true)

/** What the interruption rules and the input start ask of the Android route. */
class AndroidInterruptionTest {

    private val log = CallLog()
    private val bluetooth = FakeBluetooth(log)
    private val catalog = FakeCatalog(BUILT_IN)
    private val events: MutableList<EngineEvent> = mutableListOf()
    private val record = FakeRecord(RecordSpec(48_000, 1, PcmEncoding.FLOAT32, 6, null), 0, log)

    private fun TestScope.routing(sdk: Int = 34) =
        AndroidRouting(sdk, catalog, bluetooth, StandardTestDispatcher(testScheduler))

    private suspend fun TestScope.open(
        selection: InputSelection,
        onLoss: InterruptionAction,
        start: InputStart? = null,
        reportsEveryLoss: Boolean = true,
        sdk: Int = 34,
    ): MicrophoneRoute = routing(sdk).open(selection, onLoss, null, start, reportsEveryLoss).also {
        it.bind(record) { event -> events.add(event) }
        it.actualInput(record)
        // The link a followed headset asks for reports on the dispatcher of the test.
        runCurrent()
    }

    private fun TestScope.plug(device: PlatformDevice) {
        catalog.present.add(device)
        if (device == SCO) bluetooth.offered = listOf(SCO)
        catalog.changed()
        runCurrent()
    }

    private fun TestScope.unplug(device: PlatformDevice) {
        catalog.present.remove(device)
        bluetooth.offered = bluetooth.offered - device
        catalog.changed()
        runCurrent()
    }

    private fun held(): List<String> = log.calls.filter { it.startsWith("communication") || it.startsWith("sco") }

    private fun lossBeforeChange(label: String) {
        assertEquals(EngineEvent.DeviceLost, events.first(), "$label: $events")
        assertEquals(1, events.count { it == EngineEvent.DeviceLost }, "$label: $events")
        assertTrue(events.drop(1).all { it is EngineEvent.InputChanged }, "$label: $events")
    }

    @Test
    fun `a followed headset that is unplugged is a loss before it is a change`() = runTest {
        for (onLoss in listOf(InterruptionAction.PAUSE, InterruptionAction.STOP)) {
            plug(WIRED)
            val route = open(InputSelection.ConnectedHeadset(), onLoss)
            events.clear()

            unplug(WIRED)

            lossBeforeChange("$onLoss")
            route.close()
        }
    }

    @Test
    fun `a followed headset whose link goes down is a loss`() = runTest {
        plug(SCO)
        val route = open(InputSelection.ConnectedHeadset(), InterruptionAction.PAUSE)
        events.clear()

        bluetooth.link.value = LINK_DOWN
        runCurrent()
        advanceTimeBy(4_001)
        runCurrent()

        assertEquals(1, events.count { it == EngineEvent.DeviceLost }, "$events")
        route.close()
    }

    @Test
    fun `a preferred headset that takes over is no loss`() = runTest {
        plug(USB_HEADSET)
        val route = open(InputSelection.ConnectedHeadset(), InterruptionAction.STOP)
        events.clear()

        plug(WIRED)

        assertEquals(WIRED.id, record.preferred)
        assertTrue(events.none { it == EngineEvent.DeviceLost }, "$events")
        route.close()
    }

    @Test
    fun `what the system chose is lost only where every loss is reported`() = runTest {
        for (every in listOf(true, false)) {
            plug(WIRED)
            record.routed = WIRED.id
            val route = open(InputSelection.SystemDefault, InterruptionAction.PAUSE, reportsEveryLoss = every)
            events.clear()
            record.routed = BUILT_IN.id

            unplug(WIRED)

            assertEquals(if (every) 1 else 0, events.count { it == EngineEvent.DeviceLost }, "every=$every $events")
            if (every) lossBeforeChange("system default")
            route.close()
        }
    }

    @Test
    fun `a followed link is waited for as long as the start says`() = runTest {
        for ((timeout, comesUpAfter, headset) in listOf(
            Triple(10.seconds, 3.seconds, true),
            Triple(2.seconds, 3.seconds, false),
            Triple(10.seconds, 6.seconds, true),
        )) {
            bluetooth.link.value = LINK_DOWN
            catalog.present.add(SCO)
            bluetooth.offered = listOf(SCO)
            val began: Long = currentTime
            val coming = launch {
                delay(comesUpAfter)
                bluetooth.link.value = LINK_UP
            }

            val route = routing().open(
                InputSelection.ConnectedHeadset(),
                InterruptionAction.CONTINUE,
                null,
                InputStart.WaitOrFallBack(timeout),
            )
            val took: Long = currentTime - began
            route.bind(record) { events.add(it) }

            assertEquals(minOf(timeout, comesUpAfter).inWholeMilliseconds, took, "$timeout $comesUpAfter")
            assertEquals(if (headset) SCO.id else BUILT_IN.id, record.preferred, "$timeout $comesUpAfter")
            coming.cancel()
            route.close()
        }
    }

    @Test
    fun `a wait that must not do without its headset fails and gives everything back`() = runTest {
        bluetooth.link.value = LINK_DOWN
        catalog.present.add(SCO)
        bluetooth.offered = listOf(SCO)

        val refused = async {
            runCatching {
                routing().open(
                    InputSelection.ConnectedHeadset(),
                    InterruptionAction.CONTINUE,
                    null,
                    InputStart.WaitOrFail(2.seconds),
                )
            }.exceptionOrNull()
        }
        advanceTimeBy(2_001)
        runCurrent()

        assertIs<RecorderError.InputUnavailable>(assertIs<CaptureRefusedException>(refused.await()).error)
        assertEquals("communication(4).close", held().last())
        assertTrue(catalog.observers.isEmpty())
    }

    @Test
    fun `a refused link ends the wait at once`() = runTest {
        bluetooth.refuses = true
        catalog.present.add(SCO)
        bluetooth.offered = listOf(SCO)

        val route = routing().open(
            InputSelection.ConnectedHeadset(),
            InterruptionAction.CONTINUE,
            null,
            InputStart.WaitOrFallBack(30.seconds),
        )

        assertEquals(0, currentTime)
        route.close()
        assertTrue(catalog.observers.isEmpty())
    }

    @Test
    fun `a call that silences the input is told before the silencing`() = runTest {
        val harness = CaptureHarness()
        val engine = harness.engine()
        engine.open(EngineOpenSpec(request(), 1), harness.sink)
        engine.start()
        harness.sink.events.clear()
        harness.records.inCall = true

        harness.records.built.single().silence!!.invoke(true)
        harness.records.built.single().silence!!.invoke(false)

        assertEquals(
            listOf(
                EngineEvent.InPhoneCall(true),
                EngineEvent.Silenced(true),
                EngineEvent.Silenced(false),
                EngineEvent.InPhoneCall(false),
            ),
            harness.sink.events.map { it.second },
        )
        engine.close()
    }
}
