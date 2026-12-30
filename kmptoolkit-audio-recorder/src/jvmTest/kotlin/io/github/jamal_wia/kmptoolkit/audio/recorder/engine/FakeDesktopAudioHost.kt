@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAacWriter
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureSink
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioSupport
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopPermission
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow

/** A host with no sound card: the test plays the platform, calling the sinks on its own thread. */
internal class FakeDesktopAudioHost(
    override val runtime: DesktopAudioRuntime = DesktopAudioRuntime.JAVA_SOUND_ONLY,
) : DesktopAudioHost {

    var aacEncoder: Boolean = true

    override fun aacAvailable(): Boolean = aacEncoder

    /** How often [devices] was read: on a native host every read enumerates the machine's devices. */
    var deviceReads: Int = 0
        private set

    private val deviceList: MutableStateFlow<List<DesktopDevice>> = MutableStateFlow(emptyList())

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val devices: MutableStateFlow<List<DesktopDevice>> =
        object : MutableStateFlow<List<DesktopDevice>> by deviceList {
            override var value: List<DesktopDevice>
                get() = deviceList.value.also { deviceReads++ }
                set(new) {
                    deviceList.value = new
                }
        }

    val captures: MutableList<Capture> = mutableListOf()
    val renders: MutableList<Render> = mutableListOf()
    val targets: MutableList<DesktopDeviceAudioTarget> = mutableListOf()

    var voice: Set<DesktopVoiceFeature> = emptySet()
    var permissionNow: DesktopPermission = DesktopPermission.UNKNOWN
    var deviceAudio: DesktopDeviceAudioSupport =
        DesktopDeviceAudioSupport(DesktopDeviceAudioSupport.Status.UNKNOWN)

    /** What a capture stream reads back. */
    var readBack: Map<DesktopVoiceFeature, Boolean> = emptyMap()

    override fun voiceFeatures(deviceId: String?): Set<DesktopVoiceFeature> = voice

    /** Features that are on or off only together. */
    var tied: Set<DesktopVoiceFeature> = emptySet()

    override fun offersVoiceCombination(deviceId: String?, features: Set<DesktopVoiceFeature>): Boolean =
        features.none { it in tied } || features.containsAll(tied)

    override fun permission(): DesktopPermission = permissionNow

    override fun deviceAudioSupport(target: DesktopDeviceAudioTarget): DesktopDeviceAudioSupport =
        if (runtime == DesktopAudioRuntime.JAVA_SOUND_ONLY) super.deviceAudioSupport(target) else deviceAudio

    /** The rates the device opens at; every one when null. */
    var rates: Set<Int>? = null

    /** The AAC files asked for: path and total bit rate. */
    val aacFiles: MutableList<Pair<String, Int?>> = mutableListOf()
    var aacFrames: Int = 0

    override fun createAacWriter(path: String, sampleRate: Int, channelCount: Int, bitRate: Int?): DesktopAacWriter {
        aacFiles += path to bitRate
        return object : DesktopAacWriter {
            override fun write(samples: FloatArray, offset: Int, frames: Int) {
                aacFrames += frames
            }

            override fun finish() = Unit
        }
    }

    /** The device the system connects captures to, as a native host tells it. */
    var connected: String? = null

    /** What an open of the device with this id throws. */
    var openFailureFor: (String?) -> DesktopAudioError? = { null }

    /** Thrown by the next opens. */
    var openFailure: DesktopAudioError? = null

    /** Thrown by the next device-audio opens only. */
    var deviceAudioFailure: DesktopAudioError? = null

    /** Runs inside [openCapture], before the stream exists. */
    var onOpenCapture: () -> Unit = {}

    /** What a stream is given when asked for a format. */
    var granted: (DesktopStreamFormat) -> DesktopStreamFormat = { it }

    /** What a stream of the device with this id throws when started. */
    var startFailureFor: (String?) -> DesktopAudioError? = { null }

    abstract class Stream(override val format: DesktopStreamFormat) : DesktopCaptureStream {
        var running = false
            private set
        var closed = false
            private set

        /** Thrown by [start]. */
        var startFailure: DesktopAudioError? = null

        override fun start() {
            startFailure?.let { throw DesktopAudioException(it) }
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
        override var connectedDeviceId: String? = null

        override val applied: MutableStateFlow<Map<DesktopVoiceFeature, Boolean>> = MutableStateFlow(emptyMap())

        fun deliver(vararg samples: Float) = sink.onAudio(samples, samples.size / format.channelCount, null, 0)

        fun zeros(frames: Int) = sink.onAudio(FloatArray(frames), frames, null, 0)

        fun die(error: DesktopAudioError, platformCode: Long? = null) =
            sink.onError(DesktopAudioException(error, platformCode = platformCode))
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
        openFailureFor(request.deviceId)?.let { throw DesktopAudioException(it) }
        if (rates?.contains(request.format.sampleRate) == false) {
            throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_FORMAT)
        }
        return Capture(request, sink, granted(request.format)).also { it.connectedDeviceId = connected }.also {
            it.applied.value = readBack
            it.startFailure = startFailureFor(request.deviceId)
            captures += it
        }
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
