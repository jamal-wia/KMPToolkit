package io.github.jamal_wia.kmptoolkit.core.audio.ffm.linux

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureSink
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioSupport
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceKind
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopSampleFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** A hang bound only: a test that waits this long has failed. */
private const val HANG_SECONDS: Long = 60L

private fun <T : Any> LinkedBlockingQueue<T>.next(): T =
    checkNotNull(poll(HANG_SECONDS, TimeUnit.SECONDS)) { "nothing arrived within $HANG_SECONDS s" }

private fun sink(name: String, monitor: String = "$name.monitor", bus: String? = "pci", deviceClass: String? = "sound") =
    PulseNode(name, "Sink $name", isSink = true, isMonitor = false, monitor, 48_000, 2, bus, null, deviceClass)

private fun source(name: String, bus: String? = "usb", formFactor: String? = null, monitor: Boolean = false) =
    PulseNode(name, "Source $name", isSink = false, isMonitor = monitor, null, 44_100, 1, bus, formFactor, null)

/**
 * A stream whose thread sleeps in [iterate] until the test signals it, so every test action decides when the thread
 * moves. [events] tells what the thread did.
 */
private class FakeStream(val spec: PulseStreamSpec) : PulseStream {
    val events: LinkedBlockingQueue<String> = LinkedBlockingQueue()
    private val signals: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()
    private val fragments: LinkedBlockingQueue<PulseFragment> = LinkedBlockingQueue()
    val written: LinkedBlockingQueue<List<Float>> = LinkedBlockingQueue()

    val node: MutableStateFlow<String> = MutableStateFlow(spec.device ?: if (spec.capture) "mic" else "speaker")
    override val deviceName: String get() = node.value
    val error: MutableStateFlow<Int> = MutableStateFlow(0)

    /** Values the server would take; each write takes its share. */
    val room: MutableStateFlow<Int> = MutableStateFlow(0)
    val latency: MutableStateFlow<Long> = MutableStateFlow(0L)

    fun signal() = signals.put(Unit)

    fun deliver(vararg samples: Float, ageMicros: Long? = null) {
        fragments.put(PulseFragment(samples, samples.size, ageMicros))
        signal()
    }

    fun hole(length: Int) {
        fragments.put(PulseFragment(null, length, null))
        signal()
    }

    override fun iterate(timeoutMillis: Int): Int {
        if (timeoutMillis > 0) signals.next()
        return error.value
    }

    override fun wake() = signal()

    override fun cork(corked: Boolean) = events.put(if (corked) "cork" else "uncork")

    override fun flush() = events.put("flush")

    override fun peek(): PulseFragment? = fragments.poll()

    override fun writableSamples(): Int = room.value

    override fun write(samples: FloatArray, count: Int): Int {
        room.update { it - count }
        written.put(samples.copyOf(count).toList())
        return 0
    }

    override fun latencyMicros(): Long = latency.value

    override fun dispose() = events.put("dispose")
}

private class FakePulse : PulseApi {
    val nodes: MutableStateFlow<List<PulseNode>> =
        MutableStateFlow(listOf(sink("speaker"), source("mic"), source("speaker.monitor", monitor = true)))
    val defaultSink: MutableStateFlow<String> = MutableStateFlow("speaker")

    val streams: CopyOnWriteArrayList<FakeStream> = CopyOnWriteArrayList()

    override fun snapshot(): PulseSnapshot = PulseSnapshot(nodes.value, defaultSink.value, "mic")

    override fun open(spec: PulseStreamSpec): PulseStream = FakeStream(spec).also { streams += it }
}

private class Block(val samples: List<Float>, val time: Long?, val gap: Long)

private class Sink : DesktopCaptureSink {
    val blocks: LinkedBlockingQueue<Block> = LinkedBlockingQueue()
    val errors: LinkedBlockingQueue<DesktopAudioException> = LinkedBlockingQueue()
    val routes: LinkedBlockingQueue<String> = LinkedBlockingQueue()

    override fun onAudio(buffer: FloatArray, frames: Int, captureTimeNanos: Long?, platformGapFrames: Long) {
        blocks.put(Block(buffer.copyOf(frames).toList(), captureTimeNanos, platformGapFrames))
    }

    override fun onError(error: DesktopAudioException) = errors.put(error)

    override fun onRouteChanged(device: DesktopDevice) = routes.put(device.id)
}

@OptIn(ExperimentalCoroutinesApi::class)
class LinuxAudioHostTest {

    private val api = FakePulse()
    private val sink = Sink()

    private fun TestScope.host() = LinuxAudioHost(api, backgroundScope, nanoTime = { 10_000_000_000L })

    private fun request(rate: Int = 16_000, id: String? = null) =
        DesktopStreamRequest(DesktopStreamFormat(rate, 1, DesktopSampleFormat.FLOAT32), id, framesPerBuffer = 4)

    private fun TestScope.tick() {
        advanceTimeBy(1.seconds)
        runCurrent()
    }

    @Test
    fun devicesLeaveOutMonitorsAndSayKindAndDefaults() = runTest {
        api.nodes.value = listOf(
            sink("speaker"),
            sink("null", bus = null, deviceClass = "abstract"),
            source("mic"),
            source("headset", bus = "bluetooth"),
            source("jack", bus = "pci", formFactor = "headset"),
            source("speaker.monitor", monitor = true),
        )

        val devices: List<DesktopDevice> = host().devices.value

        assertEquals(listOf("speaker", "null", "mic", "headset", "jack"), devices.map { it.id })
        assertEquals(
            listOf(
                DesktopDeviceKind.BUILT_IN,
                DesktopDeviceKind.VIRTUAL,
                DesktopDeviceKind.USB,
                DesktopDeviceKind.BLUETOOTH,
                DesktopDeviceKind.WIRED,
            ),
            devices.map { it.kind },
        )
        assertEquals(listOf("speaker"), devices.filter { it.isDefaultOutput }.map { it.id })
        assertEquals(listOf("mic"), devices.filter { it.isDefaultInput }.map { it.id })
    }

    @Test
    fun aNamedDeviceIsPinnedAndAnUnknownOneNotOpened() = runTest {
        val host = host()

        host.openCapture(request(id = "mic"), sink).close()
        host.openCapture(request(), sink).close()
        val monitor = assertFailsWith<DesktopAudioException> {
            host.openCapture(request(id = "speaker.monitor"), sink)
        }

        assertEquals(DesktopAudioError.DEVICE_NOT_FOUND, monitor.error)
        assertEquals(listOf(true, false), api.streams.map { it.spec.pinned })
        assertEquals(listOf("mic", null), api.streams.map { it.spec.device })
    }

    @Test
    fun captureCutsFragmentsIntoBlocksAndKeepsAHoleInItsPlace() = runTest {
        val stream = host().openCapture(request(rate = 1_000), sink)
        assertEquals(DesktopStreamFormat(1_000, 1, DesktopSampleFormat.FLOAT32), stream.format)
        val pulse: FakeStream = api.streams.single()
        stream.start()

        pulse.deliver(1f, 2f, ageMicros = 2_000)
        pulse.hole(3)
        pulse.deliver(3f, 4f, 5f, 6f, 7f, 8f, ageMicros = 6_000)

        val before: Block = sink.blocks.next()
        assertEquals(listOf(1f, 2f), before.samples)
        assertEquals(9_998_000_000L, before.time)
        assertEquals(0L, before.gap)
        val after: Block = sink.blocks.next()
        assertEquals(listOf(3f, 4f, 5f, 6f), after.samples)
        assertEquals(9_994_000_000L, after.time)
        assertEquals(3L, after.gap)
        pulse.deliver(9f, 10f)
        val last: Block = sink.blocks.next()
        assertEquals(listOf(7f, 8f, 9f, 10f), last.samples)
        // The block starts 4 frames into the fragment whose first frame was 6 ms old.
        assertEquals(9_998_000_000L, last.time)
        stream.close()
        assertEquals(listOf("flush", "uncork", "cork", "dispose"), pulse.events.toList())
    }

    @Test
    fun aDeadStreamIsALostDeviceWithTheServersCode() = runTest {
        val stream = host().openCapture(request(), sink)
        val pulse: FakeStream = api.streams.single()
        stream.start()

        pulse.error.value = 12
        pulse.signal()

        val error: DesktopAudioException = sink.errors.next()
        assertEquals(DesktopAudioError.DEVICE_LOST, error.error)
        assertEquals(12L, error.platformCode)
        stream.close()
        assertEquals("dispose", pulse.events.last())
    }

    @Test
    fun aStreamTheServerMovedSaysWhereItIs() = runTest {
        val stream = host().openCapture(request(), sink)
        val pulse: FakeStream = api.streams.single()
        stream.start()
        assertEquals("flush", pulse.events.next())
        assertEquals("uncork", pulse.events.next())
        pulse.deliver(1f, 1f, 1f, 1f)
        sink.blocks.next()

        api.nodes.update { it + source("other") }
        pulse.node.value = "other"
        pulse.signal()

        assertEquals("other", sink.routes.next())
        stream.close()
    }

    @Test
    fun aStreamThatMovesNothingForFourSecondsIsLost() = runTest {
        val stream = host().openCapture(request(), sink)
        val pulse: FakeStream = api.streams.single()
        stream.start()
        runCurrent()

        repeat(3) { tick() }
        pulse.deliver(1f, 1f, 1f, 1f)
        sink.blocks.next()
        repeat(4) { tick() }
        assertTrue(sink.errors.isEmpty())
        tick()

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        stream.close()
    }

    @Test
    fun deviceAudioRecordsTheMonitorOfTheDefaultSinkAndFollowsIt() = runTest {
        val host = host()
        val stream = host.openDeviceAudio(DesktopDeviceAudioTarget.WholeSystem, request(), sink)
        val first: FakeStream = api.streams.single()
        assertEquals("speaker.monitor", first.spec.device)
        stream.start()
        runCurrent()
        assertEquals("flush", first.events.next())
        assertEquals("uncork", first.events.next())

        api.nodes.update { it + sink("hdmi") }
        api.defaultSink.value = "hdmi"
        tick()
        first.signal()

        assertEquals("dispose", first.events.next())
        assertEquals("hdmi.monitor", sink.routes.next())
        val second: FakeStream = api.streams.last()
        assertEquals("hdmi.monitor", second.spec.device)
        second.deliver(1f, 2f, 3f, 4f)
        assertEquals(listOf(1f, 2f, 3f, 4f), sink.blocks.next().samples)
        stream.close()
    }

    @Test
    fun onlyTheWholeSystemCanBeCaptured() = runTest {
        val host = host()

        assertEquals(
            DesktopDeviceAudioSupport.Status.SUPPORTED,
            host.deviceAudioSupport(DesktopDeviceAudioTarget.WholeSystem).status,
        )
        assertEquals(
            DesktopDeviceAudioSupport.Status.PLATFORM_CANNOT,
            host.deviceAudioSupport(DesktopDeviceAudioTarget.OwnProcess).status,
        )
        assertFailsWith<DesktopAudioException> {
            host.openDeviceAudio(DesktopDeviceAudioTarget.OtherProcess(1), request(), sink)
        }
        assertTrue(api.streams.isEmpty())
    }

    @Test
    fun playbackPadsWithSilenceAndCountsWhatTheServerNoLongerHolds() = runTest {
        val asked: MutableStateFlow<Int> = MutableStateFlow(0)
        val source = object : DesktopRenderSource {
            override fun read(buffer: FloatArray, frames: Int): Int {
                val next: Int = asked.updateAndGet { it + 1 }
                buffer.fill(next.toFloat())
                return if (next > 1) 2 else frames
            }

            override fun onError(error: DesktopAudioException) = Unit
        }
        val stream = host().openRender(request(rate = 1_000), source)
        val pulse: FakeStream = api.streams.single()
        pulse.latency.value = 3_000
        pulse.room.value = 8
        stream.start()

        assertContentEquals(listOf(1f, 1f, 1f, 1f), pulse.written.next())
        assertContentEquals(listOf(2f, 2f, 0f, 0f), pulse.written.next())
        stream.stop()
        // 8 frames were queued, the server still holds 3 ms of them.
        assertEquals(5L, stream.playedFrames.value)
        assertEquals(0L, stream.latencyFrames)
        assertEquals(listOf("uncork", "cork"), pulse.events.toList())

        stream.flush()
        assertEquals(8L, stream.playedFrames.value)
        stream.start()
        assertTrue(generateSequence { pulse.events.next() }.take(4).toList().takeLast(2) == listOf("flush", "uncork"))
        stream.close()
    }

    @Test
    fun aClosedStreamIsFreedOnceAndStaysClosed() = runTest {
        val stream = host().openCapture(request(), sink)
        val pulse: FakeStream = api.streams.single()

        stream.close()
        stream.close()
        stream.start()
        stream.stop()

        assertEquals(listOf("dispose"), pulse.events.toList())
        assertNull(sink.errors.poll())
    }
}
