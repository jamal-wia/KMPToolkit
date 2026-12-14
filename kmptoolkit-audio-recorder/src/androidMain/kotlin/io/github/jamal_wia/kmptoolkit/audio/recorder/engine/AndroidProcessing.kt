@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/** The audio effects of the platform, one per processing feature. */
internal interface EffectsPort {
    /** Whether the device has an effect for [feature]; false for a feature Android has no effect for. */
    fun isAvailable(feature: ProcessingFeature): Boolean

    /** Null when the platform cannot create the effect for this session. */
    fun create(feature: ProcessingFeature, sessionId: Int): EffectHandle?
}

internal interface EffectHandle {
    /** What the effect reports, or null when it cannot be read. */
    val enabled: Boolean?

    fun setEnabled(enabled: Boolean)

    fun release()
}

/**
 * Processing on Android. Nothing on by default: an unprocessed source where the device declares one, else
 * `VOICE_RECOGNITION`, which the compatibility definition requires to come without noise suppression and gain control.
 * Echo cancellation or noise suppression switch to `VOICE_COMMUNICATION` and hold an effect for every feature, so that
 * a feature the source inserts by itself can be turned off and read back.
 */
internal class AndroidProcessing(
    private val effects: EffectsPort,
    private val unprocessedSupported: () -> Boolean,
) : CaptureProcessing {

    override fun refusal(request: ProcessingRequest): RecorderError? {
        if (request.voiceIsolation == Toggle.On) {
            return unsupported(ProcessingFeature.VOICE_ISOLATION, UnsupportedCode.PLATFORM_CANNOT)
        }
        val missing: ProcessingFeature? = requested(request).firstOrNull { !effects.isAvailable(it) }
        return missing?.let { unsupported(it, UnsupportedCode.HARDWARE_ABSENT) }
    }

    override fun support(feature: ProcessingFeature): Support = when {
        feature == ProcessingFeature.VOICE_ISOLATION -> Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        effects.isAvailable(feature) -> Support.Supported
        else -> Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
    }

    override fun source(request: ProcessingRequest): Int = when {
        communication(request) -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
        requested(request).isNotEmpty() -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        unprocessedSupported() -> MediaRecorder.AudioSource.UNPROCESSED
        else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
    }

    override fun attach(sessionId: Int, request: ProcessingRequest): AttachedProcessing {
        val held: MutableList<EffectHandle> = mutableListOf()
        val applied: Map<ProcessingFeature, Applied> = EFFECT_FEATURES.associateWith { feature ->
            val wanted: Boolean = feature in requested(request)
            // Without the communication source nothing inserts an effect that was not asked for.
            if (!wanted && !communication(request)) return@associateWith Applied.Off
            val handle: EffectHandle = effects.create(feature, sessionId) ?: return@associateWith Applied.Unknown
            held.add(handle)
            handle.setEnabled(wanted)
            when (handle.enabled) {
                true -> Applied.On
                false -> Applied.Off
                null -> Applied.Unknown
            }
        }
        return object : AttachedProcessing {
            override val applied: AppliedProcessing = AppliedProcessing(
                noiseSuppression = applied.getValue(ProcessingFeature.NOISE_SUPPRESSION),
                echoCancellation = applied.getValue(ProcessingFeature.ECHO_CANCELLATION),
                gainControl = applied.getValue(ProcessingFeature.GAIN_CONTROL),
                voiceIsolation = Applied.Off,
                systemMicrophoneMode = null,
            )

            override fun release() {
                held.forEach { it.release() }
                held.clear()
            }
        }
    }

    private fun requested(request: ProcessingRequest): List<ProcessingFeature> = buildList {
        if (request.noiseSuppression == Toggle.On) add(ProcessingFeature.NOISE_SUPPRESSION)
        if (request.echoCancellation == Toggle.On) add(ProcessingFeature.ECHO_CANCELLATION)
        if (request.gainControl == Toggle.On) add(ProcessingFeature.GAIN_CONTROL)
    }

    private fun communication(request: ProcessingRequest): Boolean =
        request.noiseSuppression == Toggle.On || request.echoCancellation == Toggle.On

    private fun unsupported(feature: ProcessingFeature, code: UnsupportedCode): RecorderError =
        RecorderError.UnsupportedProcessing(feature, Unsupported(code))

    private companion object {
        val EFFECT_FEATURES: List<ProcessingFeature> = listOf(
            ProcessingFeature.NOISE_SUPPRESSION,
            ProcessingFeature.ECHO_CANCELLATION,
            ProcessingFeature.GAIN_CONTROL,
        )
    }
}

/** The real effects. A platform that throws is treated as not having the effect. */
internal object AndroidEffects : EffectsPort {
    override fun isAvailable(feature: ProcessingFeature): Boolean = when (feature) {
        ProcessingFeature.NOISE_SUPPRESSION -> NoiseSuppressor.isAvailable()
        ProcessingFeature.ECHO_CANCELLATION -> AcousticEchoCanceler.isAvailable()
        ProcessingFeature.GAIN_CONTROL -> AutomaticGainControl.isAvailable()
        ProcessingFeature.VOICE_ISOLATION -> false
    }

    override fun create(feature: ProcessingFeature, sessionId: Int): EffectHandle? {
        val effect: AudioEffect = try {
            when (feature) {
                ProcessingFeature.NOISE_SUPPRESSION -> NoiseSuppressor.create(sessionId)
                ProcessingFeature.ECHO_CANCELLATION -> AcousticEchoCanceler.create(sessionId)
                ProcessingFeature.GAIN_CONTROL -> AutomaticGainControl.create(sessionId)
                ProcessingFeature.VOICE_ISOLATION -> null
            }
        } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") refused: RuntimeException) {
            null
        } ?: return null
        return object : EffectHandle {
            override val enabled: Boolean?
                get() = bestEffort { effect.enabled }

            override fun setEnabled(enabled: Boolean) {
                bestEffort { effect.setEnabled(enabled) }
            }

            override fun release() {
                bestEffort { effect.release() }
            }
        }
    }

    private inline fun <R> bestEffort(call: () -> R): R? =
        try {
            call()
        } catch (@Suppress("SwallowedException") refused: IllegalStateException) {
            null
        }
}
