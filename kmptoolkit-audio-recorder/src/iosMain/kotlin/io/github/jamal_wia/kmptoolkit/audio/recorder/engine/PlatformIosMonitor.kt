@file:OptIn(ExperimentalForeignApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineException
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineInstance
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlinx.cinterop.set
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatFloat32
import platform.AVFAudio.AVAudioPlayerNode
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionPortBluetoothA2DP
import platform.AVFAudio.AVAudioSessionPortBluetoothHFP
import platform.AVFAudio.AVAudioSessionPortBluetoothLE
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionPortHeadphones
import platform.AVFAudio.AVAudioSessionPortUSBAudio
import platform.AVFAudio.currentRoute

internal object PlatformIosMonitor : IosMonitorPlatform {

    override fun headphonesConnected(): Boolean {
        val outputs: List<*> = AVAudioSession.sharedInstance().currentRoute.outputs
        return outputs.isNotEmpty() && outputs.all { port ->
            when ((port as AVAudioSessionPortDescription).portType) {
                AVAudioSessionPortHeadphones, AVAudioSessionPortBluetoothA2DP, AVAudioSessionPortBluetoothHFP,
                AVAudioSessionPortBluetoothLE, AVAudioSessionPortUSBAudio,
                -> true
                else -> false
            }
        }
    }

    override fun createNode(engine: AudioEngineInstance, format: PcmFormat, gain: Float): MonitorNode {
        val av: AVAudioEngine = engine.engine ?: throw AudioEngineException("The audio engine is gone.")
        val playback = AVAudioFormat(
            commonFormat = AVAudioPCMFormatFloat32,
            sampleRate = format.sampleRate.toDouble(),
            channels = format.channelCount.toUInt(),
            interleaved = false,
        )
        val player = AVAudioPlayerNode()
        av.attachNode(player)
        av.connect(player, av.mainMixerNode, playback)
        player.volume = gain
        return object : MonitorNode {
            private var closed = false

            override fun schedule(samples: FloatArray, offset: Int, frames: Int, onPlayed: () -> Unit) {
                val buffer: AVAudioPCMBuffer = planarBuffer(playback, samples, offset, frames, format.channelCount)
                    ?: return onPlayed()
                player.scheduleBuffer(buffer, completionHandler = onPlayed)
            }

            override fun play() {
                if (!closed) player.play()
            }

            override fun close() {
                if (closed) return
                closed = true
                runCatching {
                    player.stop()
                    av.detachNode(player)
                }
            }
        }
    }

    private fun planarBuffer(
        format: AVAudioFormat,
        samples: FloatArray,
        offset: Int,
        frames: Int,
        channelCount: Int,
    ): AVAudioPCMBuffer? {
        val buffer = AVAudioPCMBuffer(pCMFormat = format, frameCapacity = frames.toUInt())
        val channels = buffer.floatChannelData ?: return null
        for (channel in 0 until channelCount) {
            val data = channels[channel] ?: return null
            for (frame in 0 until frames) data[frame] = samples[offset + frame * channelCount + channel]
        }
        buffer.frameLength = frames.toUInt()
        return buffer
    }
}
