@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopSampleFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import io.github.jamal_wia.kmptoolkit.core.audio.desktopAudioHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/**
 * Blocks of silence that have to be pulled after the last frame of sound before it counts as played: the line holds
 * four blocks, the stream thread one more, and one is spare.
 */
internal const val DRAIN_TAIL_BLOCKS: Int = 6

/**
 * Live playback over a [DesktopAudioHost]. A desktop output takes no part in echo cancellation here, so the usage
 * changes nothing, and Java Sound reports neither route changes nor interruptions.
 *
 * The host tells no playback position, so [drain] counts instead: the stream thread pulls a block only after the line
 * took the one before, so once [DRAIN_TAIL_BLOCKS] silent blocks have been pulled, the sound before them has left the
 * line. What the hardware holds behind the line is not counted.
 */
internal class DesktopLiveEngine(private val host: DesktopAudioHost) : LiveOutputEngine {

    private val source: MutableStateFlow<LiveRenderSource?> = MutableStateFlow(null)
    private val output: MutableStateFlow<Output?> = MutableStateFlow(null)

    override fun open(format: LiveAudioFormat, usage: LivePlaybackUsage, volume: Float): LiveResult<Unit> {
        close()
        val opened = Output(volume, format.sampleRate / 50, format.channelCount)
        val stream: DesktopRenderStream = try {
            host.openRender(
                DesktopStreamRequest(
                    DesktopStreamFormat(format.sampleRate, format.channelCount, DesktopSampleFormat.FLOAT32),
                    framesPerBuffer = opened.blockFrames,
                ),
                opened,
            )
        } catch (error: DesktopAudioException) {
            return LiveResult.Failure(
                when (error.error) {
                    DesktopAudioError.UNSUPPORTED_FORMAT ->
                        LivePlaybackError.UnsupportedFormat(format, reason = "unsupported_format")
                    DesktopAudioError.FAILED -> LivePlaybackError.EngineFailure(error)
                    else -> LivePlaybackError.OutputUnavailable(platformCode = null)
                },
            )
        }
        if (stream.format.sampleRate != format.sampleRate || stream.format.channelCount != format.channelCount) {
            stream.close()
            return LiveResult.Failure(LivePlaybackError.UnsupportedFormat(format, reason = "unsupported_format"))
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
        current.silent.value = current.tail
    }

    override suspend fun drain() {
        val current: Output = output.value ?: return
        combine(current.silent, current.running) { silent, running -> silent >= current.tail || !running }
            .first { it }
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
        val tail: Long = blockFrames.toLong() * DRAIN_TAIL_BLOCKS

        /** Silent frames pulled since the last frame of sound, at most [tail]; nothing pulled counts as played. */
        val silent: MutableStateFlow<Long> = MutableStateFlow(tail)
        val running: MutableStateFlow<Boolean> = MutableStateFlow(false)

        /** Set before the stream can be started. */
        lateinit var stream: DesktopRenderStream

        override fun read(buffer: FloatArray, frames: Int): Int {
            val from: LiveRenderSource = source.value ?: return 0
            val queued: Int = from.render(buffer, 0, frames).coerceIn(0, frames)
            if (volume != 1f) for (i in 0 until frames * channels) buffer[i] *= volume
            silent.update { if (queued > 0) (frames - queued).toLong() else minOf(tail, it + frames) }
            return frames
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

/** The engine of a backend that cannot be had: nothing opens. */
private class UnavailableLiveEngine : LiveOutputEngine {
    override fun open(format: LiveAudioFormat, usage: LivePlaybackUsage, volume: Float): LiveResult<Unit> =
        LiveResult.Failure(LivePlaybackError.UnsupportedFormat(format, reason = "unsupported_runtime"))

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
    backend: DesktopLiveBackend,
    host: (preferNative: Boolean) -> DesktopAudioHost = ::desktopAudioHost,
): LiveOutputEngine = when (backend) {
    DesktopLiveBackend.Auto -> DesktopLiveEngine(host(true))
    DesktopLiveBackend.JavaSound -> DesktopLiveEngine(host(false))
    DesktopLiveBackend.Native -> host(true)
        .takeIf { it.runtime != DesktopAudioRuntime.JAVA_SOUND_ONLY }
        ?.let(::DesktopLiveEngine)
        ?: UnavailableLiveEngine()
}
