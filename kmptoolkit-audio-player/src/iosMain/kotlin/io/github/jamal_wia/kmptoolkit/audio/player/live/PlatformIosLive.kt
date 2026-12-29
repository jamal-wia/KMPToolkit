@file:OptIn(ExperimentalForeignApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineException
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineInstance
import io.github.jamal_wia.kmptoolkit.core.audio.AudioGraph
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import platform.AVFAudio.AVAudioChannelLayout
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
import platform.AVFAudio.IOBufferDuration
import platform.AVFAudio.currentRoute
import platform.AVFAudio.outputLatency
import platform.Foundation.NSProcessInfo
import platform.posix.uname
import platform.posix.utsname

/** Kotlin does not export the layout tag macro `kAudioChannelLayoutTag_DiscreteInOrder`. */
private const val DISCRETE_IN_ORDER_TAG: UInt = 0x00930000u

/** Deinterleaved Float32. Above two channels the system gives no format without a channel layout. */
internal fun livePlaybackFormat(sampleRate: Int, channelCount: Int): AVAudioFormat =
    if (channelCount <= 2) {
        AVAudioFormat(
            commonFormat = AVAudioPCMFormatFloat32,
            sampleRate = sampleRate.toDouble(),
            channels = channelCount.toUInt(),
            interleaved = false,
        )
    } else {
        AVAudioFormat(
            commonFormat = AVAudioPCMFormatFloat32,
            sampleRate = sampleRate.toDouble(),
            interleaved = false,
            channelLayout = AVAudioChannelLayout(layoutTag = DISCRETE_IN_ORDER_TAG or channelCount.toUInt()),
        )
    }

/** Of Apple's mobile hardware only the iPhones have an earpiece: an iPad and an iPod touch do not. */
internal fun modelHasEarpiece(model: String): Boolean = model.startsWith("iPhone")

/** The model identifier, such as `iPhone16,1`; a simulator names the device it simulates in its environment. */
internal fun hardwareModel(): String =
    NSProcessInfo.processInfo.environment["SIMULATOR_MODEL_IDENTIFIER"] as String?
        ?: memScoped {
            val system: utsname = alloc<utsname>()
            uname(system.ptr)
            system.machine.toKString()
        }

internal object PlatformIosLive : IosLivePlatform {

    // The hardware model rather than UIDevice: this is asked off the main thread, where UIKit is not to be read.
    override fun hasEarpiece(): Boolean = modelHasEarpiece(hardwareModel())

    override fun outputRoute(): AudioOutputKind {
        val port = AVAudioSession.sharedInstance().currentRoute.outputs.firstOrNull() as AVAudioSessionPortDescription?
        return when (port?.portType) {
            null -> AudioOutputKind.UNKNOWN
            AVAudioSessionPortBuiltInSpeaker -> AudioOutputKind.LOUDSPEAKER
            AVAudioSessionPortBuiltInReceiver -> AudioOutputKind.EARPIECE
            AVAudioSessionPortHeadphones -> AudioOutputKind.WIRED
            AVAudioSessionPortUSBAudio -> AudioOutputKind.USB
            AVAudioSessionPortBluetoothA2DP, AVAudioSessionPortBluetoothHFP, AVAudioSessionPortBluetoothLE ->
                AudioOutputKind.BLUETOOTH
            else -> AudioOutputKind.OTHER
        }
    }

    override fun outputDelaySeconds(): Double {
        val session: AVAudioSession = AVAudioSession.sharedInstance()
        return session.outputLatency + session.IOBufferDuration
    }

    override fun createNode(engine: AudioEngineInstance, format: LiveAudioFormat, volume: Float): LiveNode {
        val av: AVAudioEngine = engine.engine ?: throw AudioEngineException("The audio engine is gone.")
        val playback: AVAudioFormat = livePlaybackFormat(format.sampleRate, format.channelCount)
        val player = AVAudioPlayerNode()
        AudioGraph.attach(av, player)
        try {
            AudioGraph.connect(av, player, av.mainMixerNode, playback)
        } catch (broken: AudioEngineException) {
            val _ = runCatching { AudioGraph.detach(av, player) }
            throw broken
        }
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
                AudioGraph.schedule(player, buffer, AVAudioPlayerNodeCompletionDataPlayedBack, onPlayed)
            }

            override fun play() {
                if (!closed) AudioGraph.play(player)
            }

            override fun pause() {
                if (!closed) AudioGraph.pause(player)
            }

            override fun stop() {
                if (!closed) AudioGraph.stop(player)
            }

            override fun close() {
                if (closed) return
                closed = true
                val _ = runCatching { AudioGraph.stop(player) }
                val _ = runCatching { AudioGraph.detach(av, player) }
            }
        }
    }
}
