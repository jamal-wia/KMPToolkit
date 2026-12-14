@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureSink
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import kotlinx.coroutines.flow.MutableStateFlow

/** A host with no sound card: the test plays the platform, calling the sinks on its own thread. */
internal class FakeDesktopAudioHost(
    override val runtime: DesktopAudioRuntime = DesktopAudioRuntime.JAVA_SOUND_ONLY,
) : DesktopAudioHost {

    override val devices: MutableStateFlow<List<DesktopDevice>> = MutableStateFlow(emptyList())

    val captures: MutableList<Capture> = mutableListOf()
    val renders: MutableList<Render> = mutableListOf()
    val targets: MutableList<DesktopDeviceAudioTarget> = mutableListOf()

    /** Thrown by the next opens. */
    var openFailure: DesktopAudioError? = null

    /** Thrown by the next device-audio opens only. */
    var deviceAudioFailure: DesktopAudioError? = null

    /** Runs inside [openCapture], before the stream exists. */
    var onOpenCapture: () -> Unit = {}

    /** What a stream is given when asked for a format. */
    var granted: (DesktopStreamFormat) -> DesktopStreamFormat = { it }

    abstract class Stream(override val format: DesktopStreamFormat) : DesktopCaptureStream {
        var running = false
            private set
        var closed = false
            private set

        override fun start() {
            if (!closed) running = true
        }

        override fun stop() {
            running = false
        }

        override fun close() {
            running = false
            closed = true
        }
    }

    class Capture(val request: DesktopStreamRequest, val sink: DesktopCaptureSink, format: DesktopStreamFormat) :
        Stream(format) {
        fun deliver(vararg samples: Float) = sink.onAudio(samples, samples.size / format.channelCount, null, 0)

        fun zeros(frames: Int) = sink.onAudio(FloatArray(frames), frames, null, 0)

        fun die(error: DesktopAudioError) = sink.onError(DesktopAudioException(error))
    }

    class Render(val request: DesktopStreamRequest, val source: DesktopRenderSource, format: DesktopStreamFormat) :
        DesktopRenderStream {
        override val format: DesktopStreamFormat = format
        override val playedFrames: MutableStateFlow<Long> = MutableStateFlow(0L)
        var running = false
            private set
        var closed = false
            private set

        override fun start() {
            running = true
        }

        override fun stop() {
            running = false
        }

        override fun flush() = Unit

        override fun close() {
            running = false
            closed = true
        }
    }

    private fun refuse() {
        openFailure?.let { throw DesktopAudioException(it) }
    }

    override fun openCapture(request: DesktopStreamRequest, sink: DesktopCaptureSink): DesktopCaptureStream {
        onOpenCapture()
        refuse()
        return Capture(request, sink, granted(request.format)).also { captures += it }
    }

    override fun openRender(request: DesktopStreamRequest, source: DesktopRenderSource): DesktopRenderStream {
        refuse()
        return Render(request, source, granted(request.format)).also { renders += it }
    }

    override fun openDeviceAudio(
        target: DesktopDeviceAudioTarget,
        request: DesktopStreamRequest,
        sink: DesktopCaptureSink,
    ): DesktopCaptureStream {
        deviceAudioFailure?.let { throw DesktopAudioException(it) }
        targets += target
        return openCapture(request, sink)
    }
}
