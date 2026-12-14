@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SystemMicrophoneMode
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AppAudioBus
import io.github.jamal_wia.kmptoolkit.core.audio.AppAudioFrames
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineInstance

/** Interleaved Float32 audio of one tap buffer, already in the requested rate and channel count. */
internal class CaptureBlock(
    val samples: FloatArray,
    val frames: Int,
    /** Time of the first frame on the host clock, `null` when the platform gave none. */
    val hostTimeNanos: Long?,
    /** Frames lost right before this block because the tap could not convert them. */
    val lostFrames: Long = 0,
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

    /** For a session the app configures itself. */
    fun categoryAllowsRecording(): Boolean

    /**
     * Taps the input node and converts to [sampleRate] and [channelCount].
     *
     * @throws io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineException when the input has no usable format.
     * @throws UnsupportedChannelCount when the input has fewer channels than asked.
     */
    fun installTap(
        engine: AudioEngineInstance,
        sampleRate: Int,
        channelCount: Int,
        onBlock: (CaptureBlock) -> Unit,
    ): InputTap

    fun voiceProcessingActive(engine: AudioEngineInstance): Boolean

    fun setGainControl(engine: AudioEngineInstance, enabled: Boolean)

    fun gainControlActive(engine: AudioEngineInstance): Boolean
}

/** The platform call of app-audio capture. Runs on the shared engine's queue. */
internal fun interface IosMixerTapPlatform {
    /** Taps the engine's main mixer and converts to [sampleRate] and [channelCount]. */
    fun installMixerTap(
        engine: AudioEngineInstance,
        sampleRate: Int,
        channelCount: Int,
        onBlock: (CaptureBlock) -> Unit,
    ): InputTap
}

/** What the suite's `AVPlayer`s are playing, which does not pass through the shared engine. */
internal fun interface IosPlayerAudioPlatform {
    /** [onAudio] is called on audio threads; returns the function that ends the subscription. */
    fun subscribe(onAudio: (source: Any, audio: AppAudioFrames) -> Unit): () -> Unit
}

internal object PlatformPlayerAudio : IosPlayerAudioPlatform {
    override fun subscribe(onAudio: (source: Any, audio: AppAudioFrames) -> Unit): () -> Unit =
        AppAudioBus.subscribe { source, audio -> onAudio(source, audio) }
}

internal class UnsupportedChannelCount(val available: Int) :
    IllegalStateException("The input has only $available channel(s).")
