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
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceKind
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopSampleFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import io.github.jamal_wia.kmptoolkit.core.audio.desktopAudioHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate

/**
 * Live playback over a [DesktopAudioHost]. A voice-communication usage is told to the host, which may pair the output
 * with an echo-cancelling capture (Java Sound does not). Java Sound reports neither route changes nor interruptions.
 *
 * [drain] waits until the stream's played position, plus the latency the host tells, has passed the last frame of
 * sound. Java Sound tells no latency of the system mixer and the device, so there a drain can end that much early.
 */
internal class DesktopLiveEngine(
    private val host: DesktopAudioHost,
    private val applicationName: String? = null,
) : LiveOutputEngine {

    private val source: MutableStateFlow<LiveRenderSource?> = MutableStateFlow(null)
    private val output: MutableStateFlow<Output?> = MutableStateFlow(null)

    // A desktop asks nothing of other applications' audio, which is what MIX says.
    override fun setOtherApps(otherApps: OtherAppsAudio?): LiveResult<Unit> =
        if (otherApps == null || otherApps == OtherAppsAudio.MIX) {
            LiveResult.Success(Unit)
        } else {
            LiveResult.Failure(
                LivePlaybackError.UnsupportedOtherApps(otherApps, Unsupported(UnsupportedCode.PLATFORM_CANNOT)),
            )
        }

    override fun open(format: LiveAudioFormat, usage: LivePlaybackUsage, volume: Float): LiveResult<Unit> {
        close()
        val opened = Output(volume, format.sampleRate / 50, format.channelCount)
        val stream: DesktopRenderStream = try {
            host.openRender(
                DesktopStreamRequest(
                    DesktopStreamFormat(format.sampleRate, format.channelCount, DesktopSampleFormat.FLOAT32),
                    framesPerBuffer = opened.blockFrames,
                    voice = if (usage == LivePlaybackUsage.VOICE_COMMUNICATION) {
                        setOf(DesktopVoiceFeature.ECHO_CANCELLATION)
                    } else {
                        emptySet()
                    },
                    applicationName = applicationName,
                ),
                opened,
            )
        } catch (error: DesktopAudioException) {
            return LiveResult.Failure(
                when (error.error) {
                    DesktopAudioError.UNSUPPORTED_FORMAT ->
                        LivePlaybackError.UnsupportedFormat(format, reason = Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
                    DesktopAudioError.FAILED -> LivePlaybackError.EngineFailure(error)
                    else -> LivePlaybackError.OutputUnavailable(platformCode = null)
                },
            )
        }
        if (stream.format.sampleRate != format.sampleRate || stream.format.channelCount != format.channelCount) {
            stream.close()
            return LiveResult.Failure(LivePlaybackError.UnsupportedFormat(format, reason = Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED)))
        }
        opened.stream = stream
        output.value = opened
        return LiveResult.Success(Unit)
    }

    override fun setRenderSource(source: LiveRenderSource) {
        this.source.value = source
    }

    override fun start(): LiveResult<Unit> {
        val current: Output = output.value ?: return closed()
        current.running.value = true
        return try {
            current.stream.start()
            LiveResult.Success(Unit)
        } catch (error: DesktopAudioException) {
            current.running.value = false
            LiveResult.Failure(LivePlaybackError.EngineFailure(error))
        }
    }

    override fun pause(): LiveResult<Unit> {
        val current: Output = output.value ?: return closed()
        current.stream.stop()
        current.running.value = false
        return LiveResult.Success(Unit)
    }

    override fun flush() {
        val current: Output = output.value ?: return
        current.stream.flush()
        current.soundEnd.value = 0
    }

    override suspend fun drain() {
        val current: Output = output.value ?: return
        val stream: DesktopRenderStream = current.stream
        combine(current.soundEnd, stream.playedFrames, current.running) { end, played, running ->
            !running || end == 0L || played >= end + stream.latencyFrames
        }.first { it }
    }

    override fun close() {
        val closing: Output = output.getAndUpdate { null } ?: return
        closing.stream.close()
        closing.running.value = false
    }

    private fun closed(): LiveResult<Unit> = LiveResult.Failure(LivePlaybackError.OutputUnavailable(platformCode = null))

    private inner class Output(private val volume: Float, frames: Int, private val channels: Int) :
        DesktopRenderSource {
        val blockFrames: Int = maxOf(1, frames)

        /** How many frames had been asked for when the last frame of sound was given; 0 when nothing is queued. */
        val soundEnd: MutableStateFlow<Long> = MutableStateFlow(0L)

        // Frames asked for since open, the count the stream's played position is in. Stream thread only.
        private var pulled: Long = 0
        val running: MutableStateFlow<Boolean> = MutableStateFlow(false)

        /** Set before the stream can be started. */
        lateinit var stream: DesktopRenderStream

        override fun read(buffer: FloatArray, frames: Int): Int {
            val before: Long = pulled
            pulled += frames
            val from: LiveRenderSource = source.value ?: return 0
            val queued: Int = from.render(buffer, 0, frames).coerceIn(0, frames)
            if (volume != 1f) for (i in 0 until frames * channels) buffer[i] *= volume
            if (queued > 0) soundEnd.value = before + queued
            return frames
        }

        override fun onRouteChanged(device: DesktopDevice) {
            if (output.value === this) source.value?.onRouteChanged(device.kind.toRoute())
        }

        override fun onError(error: DesktopAudioException) {
            running.value = false
            // A report already on its way may arrive after close.
            if (output.value === this) {
                source.value?.onFailed(LivePlaybackError.OutputUnavailable(platformCode = null))
            }
        }
    }
}

private fun DesktopDeviceKind.toRoute(): AudioOutputKind = when (this) {
    DesktopDeviceKind.BUILT_IN -> AudioOutputKind.LOUDSPEAKER
    DesktopDeviceKind.WIRED -> AudioOutputKind.WIRED
    DesktopDeviceKind.USB -> AudioOutputKind.USB
    DesktopDeviceKind.BLUETOOTH -> AudioOutputKind.BLUETOOTH
    DesktopDeviceKind.LINE_IN, DesktopDeviceKind.VIRTUAL -> AudioOutputKind.OTHER
    DesktopDeviceKind.UNKNOWN -> AudioOutputKind.UNKNOWN
}

/** The engine of a backend that cannot be had: nothing opens. */
private class UnavailableLiveEngine : LiveOutputEngine {
    override fun open(format: LiveAudioFormat, usage: LivePlaybackUsage, volume: Float): LiveResult<Unit> =
        LiveResult.Failure(LivePlaybackError.UnsupportedFormat(format, reason = Unsupported(UnsupportedCode.UNSUPPORTED_RUNTIME)))

    override fun setRenderSource(source: LiveRenderSource): Unit = Unit

    override fun start(): LiveResult<Unit> =
        LiveResult.Failure(LivePlaybackError.OutputUnavailable(platformCode = null))

    override fun pause(): LiveResult<Unit> = start()

    override fun flush(): Unit = Unit

    override suspend fun drain(): Unit = Unit

    override fun close(): Unit = Unit
}

/** The output behind [backend], for the platform factory of the live player. */
internal fun desktopLiveOutputEngine(
    backend: DesktopAudioBackend,
    applicationName: String? = null,
    host: (preferNative: Boolean) -> DesktopAudioHost = ::desktopAudioHost,
): LiveOutputEngine = when (backend) {
    DesktopAudioBackend.AUTO -> DesktopLiveEngine(host(true), applicationName)
    DesktopAudioBackend.JAVA_SOUND -> DesktopLiveEngine(host(false), applicationName)
    DesktopAudioBackend.NATIVE -> host(true)
        .takeIf { it.runtime != DesktopAudioRuntime.JAVA_SOUND_ONLY }
        ?.let { DesktopLiveEngine(it, applicationName) }
        ?: UnavailableLiveEngine()
}
