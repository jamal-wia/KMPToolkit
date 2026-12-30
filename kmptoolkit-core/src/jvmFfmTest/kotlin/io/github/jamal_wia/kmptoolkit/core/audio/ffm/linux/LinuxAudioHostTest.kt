package io.github.jamal_wia.kmptoolkit.core.audio.ffm.linux

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureSink
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioSupport
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceKind
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopSampleFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

/** A hang bound only: a test that waits this long has failed. */
private const val HANG_SECONDS: Long = 60L

private fun <T : Any> LinkedBlockingQueue<T>.next(): T =
    checkNotNull(poll(HANG_SECONDS, TimeUnit.SECONDS)) { "nothing arrived within $HANG_SECONDS s" }

private fun sink(name: String, monitor: String = "$name.monitor", bus: String? = "pci", deviceClass: String? = "sound") =
    PulseNode(name, "Sink $name", isSink = true, isMonitor = false, monitor, 48_000, 2, bus, null, deviceClass)

private fun PulseNode.withPort(port: String, available: Int = PORT_AVAILABLE_YES) = PulseNode(
    name, description, isSink, isMonitor, monitorName, sampleRate, channelCount, bus, formFactor, deviceClass, port,
    portAvailable = available,
)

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
    private val taken: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()

    val node: MutableStateFlow<String> = MutableStateFlow(spec.device ?: if (spec.capture) "mic" else "speaker")

    constructor(spec: PulseStreamSpec, connected: String?, nodes: () -> List<PulseNode>) : this(spec) {
        if (connected != null && spec.device == null) node.value = connected
        server = nodes
    }

    private var server: () -> List<PulseNode> = { emptyList() }

    /** An entry for every [node] the server was asked for. */
    val looks: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()

    override fun node(): PulseNode? = server().firstOrNull { it.name == node.value }.also { looks.put(Unit) }
    override val deviceName: String get() = node.value
    val error: MutableStateFlow<Int> = MutableStateFlow(0)

    /** Values the server would take; each write takes its share. */
    val room: MutableStateFlow<Int> = MutableStateFlow(0)
    val latency: MutableStateFlow<Long> = MutableStateFlow(0L)

    /**
     * Returns once the thread of a run takes sound: what is queued before that is stale and dropped by the host.
     * Gives the events up to then.
     */
    fun awaitRun(): List<String> {
        val seen: MutableList<String> = mutableListOf()
        while (seen.lastOrNull() != "uncork") seen += events.next()
        return seen
    }

    fun signal() = signals.put(Unit)

    /** `true` while the stream thread waits in [iterate] with no signal queued: it has finished everything it was told. */
    private val idle: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /**
     * Returns once the stream thread has looked at the node and taken what was there, and waits for the next signal.
     * What the test changes afterwards is seen by the thread only after its next signal, never in the middle of a look.
     */
    fun awaitIdle() = runBlocking { withTimeout(HANG_SECONDS.seconds) { idle.first { it } } }

    fun deliver(vararg samples: Float, ageMicros: Long? = null) {
        fragments.put(PulseFragment(samples, samples.size, ageMicros))
        signal()
    }

    /** Returns once the stream thread has taken a delivered fragment: what changes afterwards comes after it. */
    fun awaitTaken() = taken.next()

    fun hole(length: Int) {
        fragments.put(PulseFragment(null, length, null))
        signal()
    }

    /** An entry for every [iterate] that begins after one has reported [error]. */
    private val reported: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()

    // Stream thread only.
    private var told: Boolean = false

    /** Ends the stream as the server does, and returns once the thread waits again after it has seen that. */
    fun die(code: Int) {
        error.value = code
        signal()
        reported.next()
    }

    override fun iterate(timeoutMillis: Int): Int {
        if (told) reported.put(Unit)
        if (timeoutMillis > 0 && signals.poll() == null) {
            idle.value = true
            try {
                signals.next()
            } finally {
                idle.value = false
            }
        }
        val result: Int = error.value
        if (result != 0) told = true
        return result
    }

    override fun wake() = signal()

    override fun cork(corked: Boolean) = events.put(if (corked) "cork" else "uncork")

    override fun flush() = events.put("flush")

    override fun peek(): PulseFragment? = fragments.poll()?.also { taken.put(Unit) }

    override fun writableSamples(): Int = room.value

    val writeError: MutableStateFlow<Int> = MutableStateFlow(0)

    override fun write(samples: FloatArray, count: Int): Int {
        room.update { it - count }
        written.put(samples.copyOf(count).toList())
        return writeError.value
    }

    override fun latencyMicros(): Long = latency.value

    override fun dispose() = events.put("dispose")
}

private class FakePulse : PulseApi {
    val nodes: MutableStateFlow<List<PulseNode>> =
        MutableStateFlow(listOf(sink("speaker"), source("mic"), source("speaker.monitor", monitor = true)))
    val defaultSink: MutableStateFlow<String> = MutableStateFlow("speaker")

    val streams: CopyOnWriteArrayList<FakeStream> = CopyOnWriteArrayList()

    /** While set, the server answers no query and opens nothing. */
    val down: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /** Where a stream that names no node is connected, `null` for the default. */
    var connectTo: String? = null

    private fun answer() {
        if (down.value) throw DesktopAudioException(DesktopAudioError.FAILED)
    }

    override fun snapshot(): PulseSnapshot {
        answer()
        return PulseSnapshot(nodes.value, defaultSink.value, "mic")
    }

    override fun open(spec: PulseStreamSpec): PulseStream {
        answer()
        if (spec.device != null && nodes.value.none { it.name == spec.device }) {
            throw DesktopAudioException(DesktopAudioError.DEVICE_NOT_FOUND)
        }
        return FakeStream(spec, connectTo) { nodes.value }.also { streams += it }
    }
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

    private val clock: MutableStateFlow<Long> = MutableStateFlow(10_000_000_000L)

    private fun TestScope.host() =
        LinuxAudioHost(api, backgroundScope, nanoTime = { clock.value }, defaultName = "app")

    private fun TestScope.follow() {
        repeat(3) { tick() }
    }

    /** A recording of the machine's sound at 1000 frames a second, started. */
    private fun TestScope.deviceAudio(): DesktopCaptureStream {
        val stream = host().openDeviceAudio(DesktopDeviceAudioTarget.WholeSystem, request(rate = 1_000), sink)
        stream.start()
        api.streams.single().awaitRun()
        runCurrent()
        return stream
    }

    private fun addHdmi() {
        api.nodes.update {
            it + sink("hdmi") + source("hdmi.monitor", monitor = true)
        }
        api.defaultSink.value = "hdmi"
    }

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
        assertEquals(listOf("flush", "uncork"), pulse.awaitRun())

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
        assertEquals(listOf("cork", "dispose"), pulse.events.toList())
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
    fun aServerThatWentAwayIsAFailureAndNotALostDevice() = runTest {
        val stream = host().openCapture(request(), sink)
        val pulse: FakeStream = api.streams.single()
        stream.start()

        pulse.error.value = 11
        pulse.signal()

        val error: DesktopAudioException = sink.errors.next()
        assertEquals(DesktopAudioError.FAILED, error.error)
        assertEquals(11L, error.platformCode)
        stream.close()
    }

    @Test
    fun deviceAudioWhoseSinkWasRemovedGoesOnWithTheNewDefaultAndReportsTheGap() = runTest {
        val stream = deviceAudio()
        val first: FakeStream = api.streams.single()
        first.deliver(1f, 2f, 3f, 4f, ageMicros = 4_000)
        assertEquals(0L, sink.blocks.next().gap)

        api.nodes.update { nodes -> nodes.filterNot { it.name == "speaker" || it.name == "speaker.monitor" } }
        first.die(12)
        clock.update { it + 3_000_000_000L }
        addHdmi()
        follow()
        first.signal()

        assertEquals("hdmi.monitor", sink.routes.next())
        val second: FakeStream = api.streams.last()
        assertEquals("hdmi.monitor", second.spec.device)
        second.deliver(5f, 6f, 7f, 8f, ageMicros = 4_000)
        val after: Block = sink.blocks.next()
        assertEquals(listOf(5f, 6f, 7f, 8f), after.samples)
        // 10.000 s were reached; the new stream starts at 12.996 s.
        assertEquals(2_996L, after.gap)
        assertTrue(sink.errors.isEmpty())
        stream.close()
    }

    @Test
    fun deviceAudioWhoseSinkWasRemovedEndsWhenNoOtherAppears() = runTest {
        val stream = deviceAudio()
        val first: FakeStream = api.streams.single()
        api.nodes.update { nodes -> nodes.filterNot { it.name == "speaker" || it.name == "speaker.monitor" } }
        first.die(12)

        repeat(6) { tick() }

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        assertEquals(1, api.streams.size)
        stream.close()
    }

    @Test
    fun streamsAreNamedAfterTheApplicationAndAConversationPlaysAsAPhoneCall() = runTest {
        val silent = object : DesktopRenderSource {
            override fun read(buffer: FloatArray, frames: Int): Int = 0

            override fun onError(error: DesktopAudioException) = Unit
        }
        val host = host()
        val named = DesktopStreamRequest(
            DesktopStreamFormat(16_000, 1, DesktopSampleFormat.FLOAT32),
            voice = setOf(DesktopVoiceFeature.ECHO_CANCELLATION),
            applicationName = "Studio",
        )

        host.openCapture(request(), sink).close()
        host.openCapture(named, sink).close()
        host.openRender(named, silent).close()

        assertEquals(listOf("app", "Studio", "Studio"), api.streams.map { it.spec.name })
        assertEquals(listOf(null, null, "phone"), api.streams.map { it.spec.role })
    }

    @Test
    fun aPlaybackTheServerConnectedElsewhereSaysSoAndACaptureTellsItsNode() = runTest {
        api.connectTo = "usb"
        api.nodes.update { it + sink("usb", bus = "usb") + source("usb") }
        val routes: LinkedBlockingQueue<String> = LinkedBlockingQueue()
        val silent = object : DesktopRenderSource {
            override fun read(buffer: FloatArray, frames: Int): Int = 0

            override fun onError(error: DesktopAudioException) = Unit

            override fun onRouteChanged(device: DesktopDevice) = routes.put(device.id)
        }
        val host = host()
        val capture = host.openCapture(request(), sink)
        val render = host.openRender(request(), silent)

        render.start()

        assertEquals("usb", routes.next())
        assertEquals("usb", capture.connectedDeviceId)
        render.close()
        capture.close()
    }

    @Test
    fun theProgramNameIsTheJarOrTheMainClass() {
        assertEquals("studio-1.2", programName("/opt/apps/studio-1.2.jar --port 1", launcher = null))
        assertEquals("com.example.MainKt", programName("com.example.MainKt a/b", launcher = null))
        assertEquals("java", programName("", launcher = null))
        assertEquals("Studio", programName("MainKt", launcher = "/opt/studio/bin/Studio"))
    }

    @Test
    fun theActivePortTellsWiredHeadphonesAndLineInputs() = runTest {
        api.nodes.value = listOf(
            sink("laptop").withPort("analog-output-headphones"),
            sink("speakers").withPort("analog-output-speaker"),
            source("jack", bus = "pci").withPort("[In] Headset"),
            source("line", bus = "pci").withPort("analog-input-linein"),
            sink("usb-dac", bus = "usb").withPort("analog-output-headphones"),
            sink("empty-jack").withPort("analog-output-headphones", PORT_AVAILABLE_NO),
            sink("blind-jack").withPort("analog-output-headphones", PORT_AVAILABLE_UNKNOWN),
            source("blind-headset", bus = "pci").withPort("analog-input-headset-mic", PORT_AVAILABLE_UNKNOWN),
        )

        assertEquals(
            listOf(
                DesktopDeviceKind.WIRED,
                DesktopDeviceKind.BUILT_IN,
                DesktopDeviceKind.WIRED,
                DesktopDeviceKind.LINE_IN,
                DesktopDeviceKind.USB,
                DesktopDeviceKind.BUILT_IN,
                DesktopDeviceKind.UNKNOWN,
                DesktopDeviceKind.WIRED,
            ),
            host().devices.value.map { it.kind },
        )
    }

    @Test
    fun pullingTheHeadphoneJackIsReportedToARunningPlayback() = runTest {
        api.nodes.update { nodes ->
            nodes.map { if (it.name == "speaker") it.withPort("analog-output-headphones") else it }
        }
        val routes: LinkedBlockingQueue<DesktopDeviceKind> = LinkedBlockingQueue()
        val silent = object : DesktopRenderSource {
            override fun read(buffer: FloatArray, frames: Int): Int = 0

            override fun onError(error: DesktopAudioException) = Unit

            override fun onRouteChanged(device: DesktopDevice) = routes.put(device.kind)
        }
        val stream = host().openRender(request(), silent)
        val pulse: FakeStream = api.streams.single()
        stream.start()
        pulse.looks.next()

        api.nodes.update { nodes ->
            nodes.map { if (it.name == "speaker") it.withPort("analog-output-speaker") else it }
        }
        // A tenth of a second later, and long before the device list is polled again.
        clock.update { it + 100_000_000L }
        pulse.signal()

        assertEquals(DesktopDeviceKind.BUILT_IN, routes.next())
        stream.close()
    }

    @Test
    fun moreThanTwoChannelsAreTakenAsTheNodeHasThem() = runTest {
        val positions = IntArray(8) { 12 + it }
        api.nodes.value = listOf(
            sink("speaker"),
            source("mic"),
            PulseNode(
                "interface", "Interface", false, false, null, 48_000, 8, "usb", null, "sound", channelMap = positions,
            ),
        )
        val host = host()
        fun wanting(channels: Int, id: String) = DesktopStreamRequest(
            DesktopStreamFormat(16_000, channels, DesktopSampleFormat.FLOAT32), id, framesPerBuffer = 4,
        )

        val all = host.openCapture(wanting(8, "interface"), sink)
        val some = host.openCapture(wanting(4, "interface"), sink)
        val mono = host.openCapture(wanting(8, "mic"), sink)
        val stereo = host.openCapture(wanting(2, "interface"), sink)

        assertEquals(listOf(8, 8, 1, 2), listOf(all, some, mono, stereo).map { it.format.channelCount })
        assertEquals(listOf(8, 8, 1, 8), listOf(all, some, mono, stereo).map { it.deviceChannelCount })
        assertContentEquals(positions, api.streams[0].spec.channelMap)
        assertContentEquals(positions, api.streams[1].spec.channelMap)
        assertNull(api.streams[2].spec.channelMap)
        assertNull(api.streams[3].spec.channelMap)
        listOf(all, some, mono, stereo).forEach { it.close() }
    }

    @Test
    fun deviceAudioAsksForLargeFragmentsAndAMicrophoneForItsBlocks() = runTest {
        val host = host()

        host.openCapture(request(), sink).close()
        host.openDeviceAudio(DesktopDeviceAudioTarget.WholeSystem, request(), sink).close()

        assertEquals(listOf(4, 2_400), api.streams.map { it.spec.fragmentFrames })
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
        pulse.awaitRun()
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

        addHdmi()
        follow()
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
    fun aNamedDeviceThatIsGoneEndsItsStreamEvenWhileTheServerKeepsItRunning() = runTest {
        val stream = host().openCapture(request(id = "mic"), sink)
        val pulse: FakeStream = api.streams.single()
        stream.start()
        pulse.awaitRun()

        api.nodes.update { nodes -> nodes.filterNot { it.name == "mic" } }
        // Fewer seconds than a silent stream is given, so only the missing node can end this one.
        repeat(3) { tick() }

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        stream.close()
    }

    @Test
    fun aPinnedStreamTheServerReroutesIsLostAndDeliversNothingOfTheOtherDevice() = runTest {
        val stream = host().openCapture(request(id = "mic"), sink)
        val pulse: FakeStream = api.streams.single()
        stream.start()
        pulse.awaitRun()
        // The thread has passed its look at the node before the node changes: the block below is one the server
        // delivered after the reroute, which the thread must find out about before it takes anything.
        pulse.awaitIdle()

        pulse.node.value = "other"
        pulse.deliver(1f, 2f, 3f, 4f)

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        stream.close()
        assertTrue(sink.routes.isEmpty())
        assertTrue(sink.blocks.isEmpty())
    }

    @Test
    fun aPinnedStreamReroutedWhileStoppedIsLostOnTheNextStart() = runTest {
        val stream = host().openCapture(request(id = "mic"), sink)
        val pulse: FakeStream = api.streams.single()

        pulse.node.value = "other"
        stream.start()

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        stream.close()
        assertTrue(sink.routes.isEmpty())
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

    @Test
    fun theDeviceListIsRefreshedByPollingAndKeptWhenTheServerDoesNotAnswer() = runTest {
        val devices = host().devices
        assertEquals(listOf("speaker", "mic"), devices.value.map { it.id })

        api.nodes.update { it + source("usb") }
        assertEquals(listOf("speaker", "mic"), devices.value.map { it.id })
        repeat(2) { tick() }
        assertEquals(listOf("speaker", "mic", "usb"), devices.value.map { it.id })

        api.down.value = true
        repeat(4) { tick() }
        assertEquals(listOf("speaker", "mic", "usb"), devices.value.map { it.id })
    }

    @Test
    fun aRefusedWriteIsALostDeviceWithTheServersCode() = runTest {
        val errors: LinkedBlockingQueue<DesktopAudioException> = LinkedBlockingQueue()
        val source = object : DesktopRenderSource {
            override fun read(buffer: FloatArray, frames: Int): Int = frames

            override fun onError(error: DesktopAudioException) = errors.put(error)
        }
        val stream = host().openRender(request(), source)
        val pulse: FakeStream = api.streams.single()
        pulse.writeError.value = 12
        pulse.room.value = 4

        stream.start()

        val error: DesktopAudioException = errors.next()
        assertEquals(DesktopAudioError.DEVICE_LOST, error.error)
        assertEquals(12L, error.platformCode)
        stream.close()
    }

    @Test
    fun aMovedStreamIsDescribedFromWhatIsKnownInItsOwnDirection() = runTest {
        val routes: LinkedBlockingQueue<DesktopDevice> = LinkedBlockingQueue()
        val source = object : DesktopRenderSource {
            override fun read(buffer: FloatArray, frames: Int): Int = frames

            override fun onError(error: DesktopAudioException) = Unit

            override fun onRouteChanged(device: DesktopDevice) = routes.put(device)
        }
        val stream = host().openRender(request(), source)
        val pulse: FakeStream = api.streams.single()
        stream.start()
        assertEquals("uncork", pulse.events.next())
        // The server cannot be asked: what the stream thread tells comes from what the host knew.
        api.down.value = true

        pulse.node.value = "new"
        pulse.signal()

        val device: DesktopDevice = routes.next()
        assertEquals("new", device.id)
        assertTrue(device.isOutput)
        assertTrue(!device.isInput)
        stream.close()
    }

    @Test
    fun aCaptureTellsWhatItsNodeRunsAt() = runTest {
        val host = host()
        val named = host.openCapture(request(id = "mic"), sink)
        val unnamed = host.openCapture(request(), sink)
        val monitor = host.openDeviceAudio(DesktopDeviceAudioTarget.WholeSystem, request(), sink)

        // The default source of the fake server, then the monitor of its default sink.
        assertEquals(44_100 to 1, named.deviceSampleRate to named.deviceChannelCount)
        assertEquals(44_100 to 1, unnamed.deviceSampleRate to unnamed.deviceChannelCount)
        assertEquals(44_100 to 1, monitor.deviceSampleRate to monitor.deviceChannelCount)
        listOf(named, unnamed, monitor).forEach { it.close() }
    }

    @Test
    fun followingTheDefaultSendsOutThePartialBlockAndReportsWhatWasMissed() = runTest {
        val stream = deviceAudio()
        val first: FakeStream = api.streams.single()
        // Two frames captured at 9.990 s and 9.991 s.
        first.deliver(1f, 2f, ageMicros = 10_000)
        first.awaitTaken()
        addHdmi()
        follow()
        first.signal()

        val partial: Block = sink.blocks.next()
        assertEquals(listOf(1f, 2f), partial.samples)
        assertEquals(9_990_000_000L, partial.time)
        assertEquals(0L, partial.gap)
        assertEquals("hdmi.monitor", sink.routes.next())
        // The new stream starts at 9.996 s: 4 frames are missing after 9.992 s.
        val second: FakeStream = api.streams.last()
        second.deliver(3f, 4f, 5f, 6f, ageMicros = 4_000)
        val after: Block = sink.blocks.next()
        assertEquals(listOf(3f, 4f, 5f, 6f), after.samples)
        assertEquals(4L, after.gap)
        stream.close()
    }

    @Test
    fun aMoveThatCannotOpenEndsTheStreamAndAnotherStartTriesAgain() = runTest {
        val stream = deviceAudio()
        val first: FakeStream = api.streams.single()
        addHdmi()
        follow()
        api.down.value = true

        first.signal()

        assertEquals(DesktopAudioError.FAILED, sink.errors.next().error)
        stream.stop()
        api.down.value = false
        stream.start()
        first.awaitRun()
        first.deliver(1f, 2f, 3f, 4f)
        assertEquals(listOf(1f, 2f, 3f, 4f), sink.blocks.next().samples)
        stream.close()
    }

    @Test
    fun anIdleOutputDoesNotEndDeviceAudioAndTheSilentTimeIsReported() = runTest {
        val stream = deviceAudio()
        val pulse: FakeStream = api.streams.single()
        pulse.deliver(1f, 2f, 3f, 4f, ageMicros = 4_000)
        assertEquals(0L, sink.blocks.next().gap)

        repeat(30) { tick() }
        assertTrue(sink.errors.isEmpty())
        clock.update { it + 3_000_000_000L }
        pulse.deliver(5f, 6f, 7f, 8f, ageMicros = 4_000)

        // The recording had reached 10.000 s; the fragment was captured at 12.996 s.
        assertEquals(2_996L, sink.blocks.next().gap)
        stream.close()
    }

    @Test
    fun whatWasQueuedBeforeARunIsNotDelivered() = runTest {
        val stream = host().openCapture(request(), sink)
        val pulse: FakeStream = api.streams.single()
        pulse.deliver(9f, 9f, 9f, 9f)
        stream.start()
        assertEquals("flush", pulse.events.next())
        assertEquals("uncork", pulse.events.next())

        pulse.deliver(1f, 2f, 3f, 4f)

        assertEquals(listOf(1f, 2f, 3f, 4f), sink.blocks.next().samples)
        stream.close()
    }

    @Test
    fun closingFromTheAudioCallbackFreesTheStreamOnce() = runTest {
        val host = host()
        val holder: MutableStateFlow<DesktopCaptureStream?> = MutableStateFlow(null)
        val closing = object : DesktopCaptureSink {
            override fun onAudio(buffer: FloatArray, frames: Int, captureTimeNanos: Long?, platformGapFrames: Long) {
                holder.value?.close()
            }

            override fun onError(error: DesktopAudioException) = Unit
        }
        val stream = host.openCapture(request(), closing)
        holder.value = stream
        val pulse: FakeStream = api.streams.single()
        stream.start()
        pulse.awaitRun()

        pulse.deliver(1f, 2f, 3f, 4f)

        assertEquals(listOf("cork", "dispose"), listOf(pulse.events.next(), pulse.events.next()))
        stream.close()
        assertNull(pulse.events.poll())
    }

    @Test
    fun aBlockReadWhileFlushedIsNotQueued() = runTest {
        val reads: MutableStateFlow<Int> = MutableStateFlow(0)
        val holder: MutableStateFlow<DesktopRenderStream?> = MutableStateFlow(null)
        val source = object : DesktopRenderSource {
            override fun read(buffer: FloatArray, frames: Int): Int {
                val next: Int = reads.updateAndGet { it + 1 }
                buffer.fill(next.toFloat())
                if (next == 1) holder.value?.flush()
                return frames
            }

            override fun onError(error: DesktopAudioException) = Unit
        }
        val stream = host().openRender(request(), source)
        holder.value = stream
        val pulse: FakeStream = api.streams.single()
        pulse.room.value = 4

        stream.start()

        assertContentEquals(listOf(2f, 2f, 2f, 2f), pulse.written.next())
        stream.close()
    }
}
