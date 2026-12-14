@file:OptIn(ExperimentalForeignApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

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
import platform.AVFAudio.AVAudioPlayerNodeCompletionDataPlayedBack
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionPortBluetoothA2DP
import platform.AVFAudio.AVAudioSessionPortBluetoothHFP
import platform.AVFAudio.AVAudioSessionPortBluetoothLE
import platform.AVFAudio.AVAudioSessionPortBuiltInReceiver
import platform.AVFAudio.AVAudioSessionPortBuiltInSpeaker
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionPortHeadphones
import platform.AVFAudio.AVAudioSessionPortUSBAudio
import platform.AVFAudio.currentRoute

internal object PlatformIosLive : IosLivePlatform {

    override fun outputRoute(): LiveOutputRoute {
        val port = AVAudioSession.sharedInstance().currentRoute.outputs.firstOrNull() as AVAudioSessionPortDescription?
        return when (port?.portType) {
            null -> LiveOutputRoute.UNKNOWN
            AVAudioSessionPortBuiltInSpeaker -> LiveOutputRoute.SPEAKER
            AVAudioSessionPortBuiltInReceiver -> LiveOutputRoute.EARPIECE
            AVAudioSessionPortHeadphones -> LiveOutputRoute.WIRED
            AVAudioSessionPortUSBAudio -> LiveOutputRoute.USB
            AVAudioSessionPortBluetoothA2DP, AVAudioSessionPortBluetoothHFP, AVAudioSessionPortBluetoothLE ->
                LiveOutputRoute.BLUETOOTH
            else -> LiveOutputRoute.OTHER
        }
    }

    override fun createNode(engine: AudioEngineInstance, format: LiveAudioFormat, volume: Float): LiveNode {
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
        player.volume = volume
        return object : LiveNode {
            private var closed = false

            override fun schedule(samples: FloatArray, frames: Int, onPlayed: () -> Unit) {
                val buffer = AVAudioPCMBuffer(pCMFormat = playback, frameCapacity = frames.toUInt())
                val channels = buffer.floatChannelData ?: return onPlayed()
                for (channel in 0 until format.channelCount) {
                    val data = channels[channel] ?: return onPlayed()
                    for (frame in 0 until frames) data[frame] = samples[frame * format.channelCount + channel]
                }
                buffer.frameLength = frames.toUInt()
                player.scheduleBuffer(
                    buffer,
                    completionCallbackType = AVAudioPlayerNodeCompletionDataPlayedBack,
                ) { onPlayed() }
            }

            override fun play() {
                if (!closed) player.play()
            }

            override fun pause() {
                if (!closed) player.pause()
            }

            override fun stop() {
                if (!closed) player.stop()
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
}
