@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioBackend
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureSink
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceKind
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** 8 kHz gives blocks of 160 frames; the test plays the stream thread by calling the source. */
private const val BLOCK: Int = 160

private class Stream(val request: DesktopStreamRequest, val source: DesktopRenderSource) : DesktopRenderStream {
    override val format: DesktopStreamFormat = request.format
    var running = false
        private set
    var closed = false
        private set
    var flushed = 0
        private set

    override val playedFrames: MutableStateFlow<Long> = MutableStateFlow(0L)

    override var latencyFrames: Long = 0

    override fun start() {
        running = true
    }

    override fun stop() {
        running = false
    }

    override fun flush() {
        flushed++
    }

    override fun close() {
        running = false
        closed = true
    }

    fun pull(): FloatArray = FloatArray(BLOCK * format.channelCount).also {
        assertEquals(BLOCK, source.read(it, BLOCK))
    }
}

private class Host(override val runtime: DesktopAudioRuntime = DesktopAudioRuntime.JAVA_SOUND_ONLY) :
    DesktopAudioHost {
    override val devices: StateFlow<List<DesktopDevice>> = MutableStateFlow(emptyList())
    val streams: MutableList<Stream> = mutableListOf()
    var openFailure: DesktopAudioError? = null

    override fun openRender(request: DesktopStreamRequest, source: DesktopRenderSource): DesktopRenderStream {
        openFailure?.let { throw DesktopAudioException(it) }
        return Stream(request, source).also { streams += it }
    }

    override fun openCapture(request: DesktopStreamRequest, sink: DesktopCaptureSink): DesktopCaptureStream =
        error("no capture")

    override fun openDeviceAudio(
        target: DesktopDeviceAudioTarget,
        request: DesktopStreamRequest,
        sink: DesktopCaptureSink,
    ): DesktopCaptureStream = error("no capture")
}

/** Holds [queued] frames of the value 0.5 and pads with silence. */
private class Source(var queued: Int = 0) : LiveRenderSource {
    val failures: MutableList<LivePlaybackError> = mutableListOf()

    override fun render(destination: FloatArray, offset: Int, frames: Int): Int {
        val given: Int = minOf(queued, frames)
        queued -= given
        destination.fill(0.5f, offset, offset + given)
        destination.fill(0f, offset + given, offset + frames)
        return given
    }

    val routes: MutableList<AudioOutputKind> = mutableListOf()

    override fun onRouteChanged(output: AudioOutputKind) {
        routes += output
    }

    override fun onInterrupted() = Unit

    override fun onInterruptionEnded(shouldResume: Boolean) = Unit

    override fun onFailed(error: LivePlaybackError) {
        failures += error
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopLiveEngineTest {

    private val format = LiveAudioFormat(8_000, 1)
    private val host = Host()
    private val source = Source()

    private fun engine(volume: Float = 1f): DesktopLiveEngine {
        val engine = DesktopLiveEngine(host)
        assertIs<LiveResult.Success<Unit>>(engine.open(format, LivePlaybackUsage.MEDIA, volume))
        engine.setRenderSource(source)
        assertIs<LiveResult.Success<Unit>>(engine.start())
        return engine
    }

    @Test
    fun `only the focus a desktop follows anyway is taken`() {
        val engine = DesktopLiveEngine(host)

        for (focus in (listOf(null) + OtherAppsAudio.entries)) {
            val taken: Boolean = engine.setOtherApps(focus) is LiveResult.Success
            assertEquals(focus == null || focus == OtherAppsAudio.MIX, taken, "$focus")
        }
    }

    @Test
    fun `the line pulls the source and applies the volume`() {
        engine(volume = 0.5f)
        source.queued = 2

        val block: FloatArray = host.streams.single().pull()

        assertContentEquals(floatArrayOf(0.25f, 0.25f, 0f), block.copyOf(3))
        assertTrue(host.streams.single().running)
    }

    @Test
    fun `drain ends only once the device has played the last frame of sound and its latency`() = runTest {
        val engine = engine()
        val stream = host.streams.single()
        stream.latencyFrames = 40
        source.queued = BLOCK / 2
        stream.pull()
        stream.pull()
        var drained = false
        val waiting = launch {
            engine.drain()
            drained = true
        }

        // The sound ends after half a block; 40 more frames are on their way to the ear.
        stream.playedFrames.value = BLOCK / 2 + 39L
        runCurrent()
        assertFalse(drained)
        stream.playedFrames.value = BLOCK / 2 + 40L
        runCurrent()

        assertTrue(drained)
        waiting.join()
    }

    @Test
    fun `drain does not wait when nothing is in the line`() = runTest {
        val engine = engine()
        engine.drain()
        source.queued = BLOCK
        host.streams.single().pull()
        engine.flush()

        engine.drain()

        assertEquals(1, host.streams.single().flushed)
    }

    @Test
    fun `pausing, closing or losing the output ends a drain`() = runTest {
        val stops: List<(DesktopLiveEngine, Stream) -> Unit> = listOf(
            { engine, _ -> engine.pause() },
            { engine, _ -> engine.close() },
            { _, stream -> stream.source.onError(DesktopAudioException(DesktopAudioError.DEVICE_LOST)) },
        )
        for (stop in stops) {
            val engine = engine()
            val stream = host.streams.last()
            source.queued = BLOCK
            stream.pull()
            val waiting = launch { engine.drain() }
            runCurrent()
            assertFalse(waiting.isCompleted)

            stop(engine, stream)
            runCurrent()

            assertTrue(waiting.isCompleted)
        }
        assertEquals(listOf<LivePlaybackError>(LivePlaybackError.OutputUnavailable(null)), source.failures)
    }

    @Test
    fun `an output that cannot be opened is a typed failure`() {
        val engine = DesktopLiveEngine(host)
        host.openFailure = DesktopAudioError.UNSUPPORTED_FORMAT
        val refused = assertIs<LiveResult.Failure>(engine.open(format, LivePlaybackUsage.MEDIA, 1f))
        assertIs<LivePlaybackError.UnsupportedFormat>(refused.error)
        host.openFailure = DesktopAudioError.BUSY
        val busy = assertIs<LiveResult.Failure>(engine.open(format, LivePlaybackUsage.MEDIA, 1f))
        assertEquals(LivePlaybackError.OutputUnavailable(null), busy.error)
        assertIs<LiveResult.Failure>(engine.start())
        engine.close()
    }

    @Test
    fun `a voice usage is told to the host and a moved output reaches the source`() {
        val engine = DesktopLiveEngine(host)
        engine.open(format, LivePlaybackUsage.VOICE_COMMUNICATION, 1f)
        engine.setRenderSource(source)
        val stream = host.streams.single()

        stream.source.onRouteChanged(
            DesktopDevice("bt", "Headset", isInput = false, isOutput = true, kind = DesktopDeviceKind.BLUETOOTH),
        )

        assertEquals(setOf(DesktopVoiceFeature.ECHO_CANCELLATION), stream.request.voice)
        assertEquals(listOf(AudioOutputKind.BLUETOOTH), source.routes)
        engine.close()
    }

    @Test
    fun `close releases the line once`() {
        val engine = engine()

        engine.close()
        engine.close()

        assertTrue(host.streams.single().closed)
        assertIs<LiveResult.Failure>(engine.start())
    }

    @Test
    fun `the native backend without a native host opens nothing`() {
        val asked = mutableListOf<Boolean>()
        val javaSound: (Boolean) -> DesktopAudioHost = { asked += it; host }

        val native = desktopLiveOutputEngine(DesktopAudioBackend.NATIVE, host = javaSound)
        desktopLiveOutputEngine(DesktopAudioBackend.AUTO, host = javaSound)
        desktopLiveOutputEngine(DesktopAudioBackend.JAVA_SOUND, host = javaSound)

        val refused = assertIs<LiveResult.Failure>(native.open(format, LivePlaybackUsage.MEDIA, 1f))
        assertEquals(LivePlaybackError.UnsupportedFormat(format, Unsupported(UnsupportedCode.UNSUPPORTED_RUNTIME)), refused.error)
        assertEquals(listOf(true, true, false), asked)
        val real = desktopLiveOutputEngine(DesktopAudioBackend.NATIVE) { Host(DesktopAudioRuntime.NATIVE_WINDOWS) }
        assertIs<DesktopLiveEngine>(real)
    }
}
