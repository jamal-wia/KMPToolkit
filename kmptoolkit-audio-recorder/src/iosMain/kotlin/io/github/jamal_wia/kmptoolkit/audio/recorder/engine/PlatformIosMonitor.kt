@file:OptIn(ExperimentalForeignApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineException
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineInstance
import io.github.jamal_wia.kmptoolkit.core.audio.AudioGraph
import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioInputNode
import platform.AVFAudio.AVAudioMixerNode
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionPortBluetoothA2DP
import platform.AVFAudio.AVAudioSessionPortBluetoothHFP
import platform.AVFAudio.AVAudioSessionPortBluetoothLE
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionPortHeadphones
import platform.AVFAudio.AVAudioSessionPortUSBAudio
import platform.AVFAudio.currentRoute
import platform.AVFAudio.inputAvailable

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

    override fun createNode(engine: AudioEngineInstance, gain: Float): MonitorNode {
        val av: AVAudioEngine = engine.engine ?: throw AudioEngineException("The audio engine is gone.")
        val input: AVAudioInputNode = av.inputNode
        val format = input.outputFormatForBus(0u)
        // Connecting a bus without a usable format raises; refused here so that the reason is readable.
        if (format.sampleRate <= 0.0 || format.channelCount == 0u || !AVAudioSession.sharedInstance().inputAvailable) {
            throw AudioEngineException("The device has no usable audio input.")
        }
        val level = AVAudioMixerNode()
        AudioGraph.attach(av, level)
        try {
            AudioGraph.connect(av, input, level, format)
            AudioGraph.connect(av, level, av.mainMixerNode, format)
        } catch (broken: AudioEngineException) {
            val _ = runCatching { AudioGraph.detach(av, level) }
            throw broken
        }
        level.outputVolume = gain
        return object : MonitorNode {
            private var closed = false

            override fun setMuted(muted: Boolean) {
                if (!closed) level.outputVolume = if (muted) 0f else gain
            }

            override fun close() {
                if (closed) return
                closed = true
                val _ = runCatching { AudioGraph.detach(av, level) }
            }
        }
    }
}
