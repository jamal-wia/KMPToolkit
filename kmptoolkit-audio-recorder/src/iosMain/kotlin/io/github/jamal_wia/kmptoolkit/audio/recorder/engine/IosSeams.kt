@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceId
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SystemMicrophoneMode
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AppAudioBus
import io.github.jamal_wia.kmptoolkit.core.audio.AppAudioSubscription
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineInstance

/** Interleaved Float32 audio of one tap buffer, in the requested rate and the channel count of the tapped bus. */
internal class CaptureBlock(
    val samples: FloatArray,
    val frames: Int,
    /** Time of the first frame on the host clock, `null` when the platform gave none. */
    val hostTimeNanos: Long?,
    /** Frames lost right before this block because the tap could not convert them. */
    val lostFrames: Long = 0,
    val channelCount: Int = 1,
)

internal interface InputTap {
    /** Format of the input bus the tap reads. */
    val deviceSampleRate: Int
    val deviceChannelCount: Int

    /** Idempotent, never throws. */
    fun remove()
}

/** The system's microphone mode (Standard, Voice Isolation, Wide Spectrum), which only the user switches. */
internal interface MicrophoneModePort {
    fun microphoneMode(): SystemMicrophoneMode?

    fun showMicrophoneModePicker(): Support
}

/** Every platform call of the capture engine. The tap functions run on the shared engine's queue. */
internal interface IosCapturePlatform : MicrophoneModePort {
    fun permission(): PermissionState

    /** Input ports the session offers now. */
    fun inputs(): List<AudioDeviceInfo>

    /** The input port of the current route. */
    fun currentInput(): AudioDeviceInfo?

    /** Where playback of the current route goes; null when it has no output. */
    fun currentOutput(): AudioOutputKind? = null

    /** For a session the app configures itself. */
    fun categoryAllowsRecording(): Boolean

    /**
     * Taps the input node and converts to [sampleRate]; the channels stay those of the input.
     *
     * @throws io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineException when the input has no usable format.
     */
    fun installTap(
        engine: AudioEngineInstance,
        sampleRate: Int,
        onBlock: (CaptureBlock) -> Unit,
    ): InputTap

    fun voiceProcessingActive(engine: AudioEngineInstance): Boolean

    fun setGainControl(engine: AudioEngineInstance, enabled: Boolean)

    fun gainControlActive(engine: AudioEngineInstance): Boolean

    /** How much voice processing lowers other audio; [strong] is the system's usual level. */
    fun setDucking(engine: AudioEngineInstance, strong: Boolean) {
    }

    /** Asks the built-in microphone for stereo; false when the hardware has none. */
    fun requestStereo(port: AudioDeviceId): Boolean = false

    /** Asks the session for [count] input channels, as many as the route has at most. */
    fun preferInputChannels(count: Int) {
    }

    /** Takes back what [preferInputChannels] asked for. */
    fun resetInputChannels() {
    }

    /** Takes back what [requestStereo] asked for. */
    fun resetStereo() {
    }
}

/** The platform call of app-audio capture. Runs on the shared engine's queue. */
internal fun interface IosMixerTapPlatform {
    /** Taps the engine's main mixer and converts to [sampleRate]; the channels stay those of the mixer. */
    fun installMixerTap(
        engine: AudioEngineInstance,
        sampleRate: Int,
        onBlock: (CaptureBlock) -> Unit,
    ): InputTap
}

/** What the suite's `AVPlayer`s are playing, which does not pass through the shared engine. */
internal fun interface IosPlayerAudioPlatform {
    fun subscribe(): AppAudioSubscription
}

internal object PlatformPlayerAudio : IosPlayerAudioPlatform {
    override fun subscribe(): AppAudioSubscription = AppAudioBus.subscribe()
}
