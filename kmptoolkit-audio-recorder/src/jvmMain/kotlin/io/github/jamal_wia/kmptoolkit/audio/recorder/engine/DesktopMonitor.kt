@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopSampleFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate

/** Blocks waiting to be played; a late output loses the oldest, so that what is heard stays close to now. */
internal const val MONITOR_QUEUE_BLOCKS: Int = 4

/**
 * Hearing yourself through a playback stream of the host, fed by the recorder. A desktop host does not tell whether
 * the output is a headphone, so a monitoring that requires one is refused.
 */
internal class DesktopMonitor(private val host: DesktopAudioHost) : MonitorPort {

    private val playing: MutableStateFlow<Playing?> = MutableStateFlow(null)

    override fun support(monitoring: Monitoring, format: PcmFormat): Support =
        if (monitoring.requireHeadphones) no(UnsupportedCode.UNSUPPORTED_RUNTIME) else Support.Supported

    override fun start(monitoring: Monitoring, format: PcmFormat, onLost: () -> Unit): Support {
        stop()
        val answer: Support = support(monitoring, format)
        if (answer != Support.Supported) return answer
        val queue = Playing(monitoring.gain, format.channelCount, onLost)
        try {
            val stream: DesktopRenderStream = host.openRender(
                DesktopStreamRequest(
                    DesktopStreamFormat(format.sampleRate, format.channelCount, DesktopSampleFormat.FLOAT32),
                    framesPerBuffer = maxOf(1, format.sampleRate / 100),
                ),
                queue,
            )
            queue.stream.value = stream
            playing.value = queue
            stream.start()
        } catch (error: DesktopAudioException) {
            stop()
            queue.close()
            return when (error.error) {
                DesktopAudioError.UNSUPPORTED_FORMAT -> no(UnsupportedCode.COMBINATION_NOT_OFFERED)
                DesktopAudioError.DEVICE_NOT_FOUND -> no(UnsupportedCode.HARDWARE_ABSENT)
                else -> no(UnsupportedCode.PLATFORM_CANNOT)
            }
        }
        return Support.Supported
    }

    override fun write(samples: FloatArray, offset: Int, frames: Int) {
        val current: Playing = playing.value ?: return
        val copy = FloatArray(frames * current.channels) { (samples[offset + it] * current.gain).coerceIn(-1f, 1f) }
        current.blocks.trySend(copy)
    }

    override fun stop() {
        playing.getAndUpdate { null }?.close()
    }

    private fun no(code: UnsupportedCode): Support = Support.No(Unsupported(code))

    private class Playing(val gain: Float, val channels: Int, private val onLost: () -> Unit) : DesktopRenderSource {
        val blocks: Channel<FloatArray> = Channel(MONITOR_QUEUE_BLOCKS, BufferOverflow.DROP_OLDEST)
        val stream: MutableStateFlow<DesktopRenderStream?> = MutableStateFlow(null)

        // The block being played, touched by the stream thread only.
        private var block: FloatArray? = null
        private var offset: Int = 0

        override fun read(buffer: FloatArray, frames: Int): Int {
            val wanted: Int = frames * channels
            var filled = 0
            while (filled < wanted) {
                val current: FloatArray = block ?: blocks.tryReceive().getOrNull() ?: break
                val step: Int = minOf(current.size - offset, wanted - filled)
                current.copyInto(buffer, filled, offset, offset + step)
                filled += step
                offset += step
                if (offset == current.size) {
                    block = null
                    offset = 0
                } else {
                    block = current
                }
            }
            return filled / channels
        }

        override fun onError(error: DesktopAudioException) = onLost()

        fun close() {
            stream.getAndUpdate { null }?.close()
        }
    }
}
