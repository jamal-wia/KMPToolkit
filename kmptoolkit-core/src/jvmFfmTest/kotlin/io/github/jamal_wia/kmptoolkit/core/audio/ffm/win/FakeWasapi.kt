package io.github.jamal_wia.kmptoolkit.core.audio.ffm.win

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureSink
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopPermission
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import java.lang.foreign.MemorySegment
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

/** A hang bound only: a test that waits this long has failed. */
private const val HANG_SECONDS: Long = 60L

internal fun <T : Any> LinkedBlockingQueue<T>.next(): T =
    checkNotNull(poll(HANG_SECONDS, TimeUnit.SECONDS)) { "nothing arrived within $HANG_SECONDS s" }

internal fun anEndpoint(id: String, input: Boolean, rate: Int = 48_000, channels: Int = 2): WinEndpoint =
    WinEndpoint(DesktopDevice(id, id, isInput = input, isOutput = !input), rate, channels)

/** A stream thread sleeps here until the test, or the host, has something for it. */
internal class FakeSignal : WinSignal {
    private val set: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()
    val closed: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()

    override fun set() {
        set.put(Unit)
    }

    /** How long each sleep was asked to last, in order; a test that drives retries reads it. */
    val waits: LinkedBlockingQueue<Int> = LinkedBlockingQueue()

    override fun await(millis: Int) {
        waits.put(millis)
        set.next()
    }

    /** Returns when the thread is about to sleep for [millis]. */
    fun awaitSleepOf(millis: Int) {
        while (true) if (waits.next() == millis) return
    }

    override fun close() {
        closed.put(Unit)
    }
}

internal abstract class FakeClient(val spec: WinClientSpec, val signal: WinSignal?) : WinClient {
    override val sampleRate: Int = spec.sampleRate
    override val channelCount: Int = spec.channelCount
    val calls: LinkedBlockingQueue<String> = LinkedBlockingQueue()
    var startFailure: DesktopAudioException? = null

    val source: String
        get() = when (val from: WinSource = spec.source) {
            is WinSource.Endpoint -> if (from.loopback) "${from.id} loopback" else from.id
            is WinSource.Process -> "process ${from.pid}"
        }

    override fun start() {
        startFailure?.let { throw it }
        calls.put("start")
    }

    override fun stop() {
        calls.put("stop")
    }

    override fun dispose() {
        calls.put("dispose")
    }
}

private class Packet(
    val samples: FloatArray,
    val timeNanos: Long?,
    val position: Long?,
    val discontinuity: Boolean,
)

internal class FakeCapture(spec: WinClientSpec, signal: WinSignal) : FakeClient(spec, signal), WinCaptureClient {
    private val packets: ConcurrentLinkedQueue<Packet> = ConcurrentLinkedQueue()
    private val failures: ConcurrentLinkedQueue<DesktopAudioException> = ConcurrentLinkedQueue()

    fun emit(
        vararg samples: Float,
        timeNanos: Long? = null,
        position: Long? = null,
        discontinuity: Boolean = false,
    ) {
        packets.add(Packet(samples, timeNanos, position, discontinuity))
        signal!!.set()
    }

    fun fail(error: DesktopAudioException) {
        failures.add(error)
        signal!!.set()
    }

    /** The outputs the client was told to listen to, in order. */
    val references: LinkedBlockingQueue<String> = LinkedBlockingQueue()

    override fun listenTo(outputId: String?) {
        references.put(outputId ?: "none")
    }

    override fun reset() {
        calls.put("reset")
    }

    override fun read(packets: WinPackets) {
        failures.poll()?.let { throw it }
        while (true) {
            val next: Packet = this.packets.poll() ?: return
            val more: Boolean = packets.packet(
                MemorySegment.ofArray(next.samples),
                next.samples.size / channelCount,
                next.timeNanos,
                next.position,
                next.discontinuity,
            )
            if (!more) return
        }
    }

    override fun applied(): Map<DesktopVoiceFeature, Boolean> = spec.voice.associateWith { true }
}

internal class FakeRender(spec: WinClientSpec, signal: WinSignal?) : FakeClient(spec, signal), WinRenderClient {
    override val bufferFrames: Int = 8
    override val latencyFrames: Long = 3L
    private val queued: MutableStateFlow<Int> = MutableStateFlow(0)
    val writes: LinkedBlockingQueue<List<Float>> = LinkedBlockingQueue()

    override fun queuedFrames(): Int = queued.value

    /** Thrown by the next [write] once, as an invalidated device does. */
    var failNextWrite: DesktopAudioException? = null

    override fun write(samples: FloatArray, frames: Int) {
        failNextWrite?.let { failNextWrite = null; throw it }
        check(queued.updateAndGet { it + frames } <= bufferFrames) { "the buffer overflowed" }
        writes.put(samples.copyOf(frames * channelCount).toList())
    }

    override fun reset() {
        queued.value = 0
        calls.put("reset")
    }

    /** The device takes [frames]. */
    fun take(frames: Int) {
        queued.update { it - frames }
        signal?.set()
    }
}

internal class FakeAacFile(var writeResult: Int = 0) : WinAacFile {
    var closes: Int = 0

    override fun write(samples: FloatArray, offset: Int, frames: Int): Int = writeResult

    override fun close(): Int {
        closes++
        return 0
    }
}

internal class FakeWasapi : WasapiApi {
    private val present: MutableStateFlow<List<WinEndpoint>> =
        MutableStateFlow(listOf(anEndpoint("mic", input = true), anEndpoint("speakers", input = false)))
    val defaultInput: MutableStateFlow<String?> = MutableStateFlow("mic")
    val defaultOutput: MutableStateFlow<String?> = MutableStateFlow("speakers")

    fun plug(added: WinEndpoint) {
        present.update { it + added }
    }

    /** Endpoints the system knows that are not active, as while a driver reloads. */
    val inactive: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())

    override fun exists(id: String): Boolean = present.value.any { it.device.id == id }

    /** Forgets the endpoint. */
    fun unplug(id: String) {
        present.update { endpoints -> endpoints.filterNot { it.device.id == id } }
    }

    /** Thrown by every capture opened while set. */
    var captureFailure: DesktopAudioException? = null

    var permission: DesktopPermission = DesktopPermission.GRANTED
    var build: Int = 26_100
    var voiceCapture: Boolean = true
    val captures: LinkedBlockingQueue<FakeCapture> = LinkedBlockingQueue()
    val renders: LinkedBlockingQueue<FakeRender> = LinkedBlockingQueue()
    val signals: LinkedBlockingQueue<FakeSignal> = LinkedBlockingQueue()
    val aacRequests: MutableList<List<Any>> = mutableListOf()
    val aacFile: FakeAacFile = FakeAacFile()

    /** Set to make every question about the default fail, as a broken audio service does. */
    val broken: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val renderRefused: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val captureRefused: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /** Endpoints that were opened to be described. */
    val described: MutableStateFlow<Int> = MutableStateFlow(0)

    override fun endpoints(): List<WinEndpoint> = present.value

    override fun endpoint(id: String, input: Boolean): WinEndpoint? {
        described.update { it + 1 }
        return present.value.firstOrNull { it.device.id == id && it.device.isInput == input }
    }

    /** The devices for calls; the plain default stands where none is set. */
    val callInput: MutableStateFlow<String?> = MutableStateFlow(null)
    val callOutput: MutableStateFlow<String?> = MutableStateFlow(null)

    override fun defaultEndpointId(input: Boolean, communications: Boolean): String? {
        if (broken.value) throw DesktopAudioException(DesktopAudioError.FAILED)
        val chosen: String? = if (communications) (if (input) callInput else callOutput).value else null
        return chosen ?: if (input) defaultInput.value else defaultOutput.value
    }

    override fun isActive(id: String): Boolean = id !in inactive.value && exists(id)

    override fun signal(): WinSignal = FakeSignal().also(signals::put)

    override fun openCapture(spec: WinClientSpec, signal: WinSignal): WinCaptureClient {
        captureFailure?.let { throw it }
        if (captureRefused.value) throw DesktopAudioException(DesktopAudioError.BUSY)
        if ((spec.source as? WinSource.Endpoint)?.id in inactive.value) {
            throw DesktopAudioException(DesktopAudioError.DEVICE_NOT_FOUND)
        }
        return FakeCapture(spec, signal).also(captures::put)
    }

    override fun openRender(spec: WinClientSpec, signal: WinSignal?): WinRenderClient {
        if (renderRefused.value) throw DesktopAudioException(DesktopAudioError.BUSY)
        return FakeRender(spec, signal).also(renders::put)
    }

    override fun hasVoiceCapture(): Boolean = voiceCapture

    override fun microphonePermission(): DesktopPermission = permission

    override fun osBuild(): Int = build

    val now: MutableStateFlow<Long> = MutableStateFlow(1_000_000_000L)

    override fun nanoTime(): Long = now.value

    var aacEncoder: Boolean = true

    override fun hasAacEncoder(): Boolean = aacEncoder

    override fun createAacFile(path: String, sampleRate: Int, channelCount: Int, bytesPerSecond: Int): WinAacFile {
        aacRequests.add(listOf(path, sampleRate, channelCount, bytesPerSecond))
        return aacFile
    }
}

internal class Block(val samples: List<Float>, val timeNanos: Long?, val gapFrames: Long)

internal class RecordingSink : DesktopCaptureSink {
    val blocks: LinkedBlockingQueue<Block> = LinkedBlockingQueue()
    val errors: LinkedBlockingQueue<DesktopAudioException> = LinkedBlockingQueue()
    val routes: LinkedBlockingQueue<String> = LinkedBlockingQueue()
    val restarts: LinkedBlockingQueue<Long> = LinkedBlockingQueue()

    override fun onRestarted(gapFrames: Long) {
        restarts.put(gapFrames)
    }

    /** Runs inside [onAudio], on the stream thread. */
    var during: () -> Unit = {}

    override fun onAudio(buffer: FloatArray, frames: Int, captureTimeNanos: Long?, platformGapFrames: Long) {
        during()
        blocks.put(Block(buffer.toList(), captureTimeNanos, platformGapFrames))
    }

    override fun onError(error: DesktopAudioException) {
        errors.put(error)
    }

    override fun onRouteChanged(device: DesktopDevice) {
        routes.put(device.id)
    }
}

/** A source of rising numbers, one for each call. */
internal class CountingSource : DesktopRenderSource {
    private var next: Float = 0f
    val errors: LinkedBlockingQueue<DesktopAudioException> = LinkedBlockingQueue()
    val routes: LinkedBlockingQueue<String> = LinkedBlockingQueue()

    override fun read(buffer: FloatArray, frames: Int): Int {
        next += 1f
        buffer.fill(next)
        return frames
    }

    override fun onError(error: DesktopAudioException) {
        errors.put(error)
    }

    override fun onRouteChanged(device: DesktopDevice) {
        routes.put(device.id)
    }

    val restarts: LinkedBlockingQueue<Long> = LinkedBlockingQueue()

    override fun onRestarted(gapFrames: Long) {
        restarts.put(gapFrames)
    }
}
