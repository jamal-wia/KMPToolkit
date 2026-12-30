@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.audio.recorder.inputSignalRefusal
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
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
 * The signal a `MediaRecorder.AudioSource` delivers, as it is reported to the app: `UNPROCESSED` is raw,
 * `VOICE_RECOGNITION` speech, `VOICE_COMMUNICATION` communication; null (playback capture) and any other source say
 * unknown.
 */
internal fun sourceSignal(source: Int?): ActualSignal = when (source) {
    MediaRecorder.AudioSource.UNPROCESSED -> ActualSignal.RAW
    MediaRecorder.AudioSource.VOICE_RECOGNITION -> ActualSignal.SPEECH
    MediaRecorder.AudioSource.VOICE_COMMUNICATION -> ActualSignal.COMMUNICATION
    MediaRecorder.AudioSource.MIC -> ActualSignal.STANDARD
    else -> ActualSignal.UNKNOWN
}

/**
 * Processing on Android. Nothing on by default: an unprocessed source where the device declares one, else
 * `VOICE_RECOGNITION`, which the compatibility definition requires to come without noise suppression and gain control.
 * Echo cancellation or noise suppression switch to `VOICE_COMMUNICATION` and hold an effect for every feature, so that
 * a feature the source inserts by itself can be turned off.
 *
 * An explicit [InputSignal.RAW] opens `UNPROCESSED`, [InputSignal.SPEECH] `VOICE_RECOGNITION` and
 * [InputSignal.STANDARD] `MIC`, and nothing else:
 * where the device cannot, the answer is a refusal, and a feature asked next to them is refused, because the features
 * need another source or an effect on top.
 *
 * Vendors may process in the audio HAL or DSP, which the effect framework neither lists nor switches off. So a feature
 * is read back [Applied.OFF] only where the source cannot carry it (anything on `UNPROCESSED`, noise suppression and
 * gain control on `VOICE_RECOGNITION`), and a feature the communication source may provide is not refused when the
 * device lists no effect for it.
 */
internal class AndroidProcessing(
    private val effects: EffectsPort,
    private val unprocessedSupported: () -> Boolean,
) : CaptureProcessing {

    override fun refusal(request: ProcessingRequest, signal: InputSignal): RecorderError? {
        if (request.voiceIsolation == Toggle.ON) {
            return unsupported(ProcessingFeature.VOICE_ISOLATION, UnsupportedCode.PLATFORM_CANNOT)
        }
        if (signal != InputSignal.AUTO) {
            (signalSupport(signal) as? Support.No)?.let { return inputSignalRefusal(it.reason) }
            // The signal is chosen exactly: a feature would need another source or an effect on top of it.
            requested(request).firstOrNull()?.let { return unsupported(it, UnsupportedCode.COMBINATION_NOT_OFFERED) }
        }
        // The communication source may do the processing itself; the read-back then says unknown.
        if (communication(request)) return null
        val missing: ProcessingFeature? = requested(request).firstOrNull { !effects.isAvailable(it) }
        return missing?.let { unsupported(it, UnsupportedCode.HARDWARE_ABSENT) }
    }

    override fun support(feature: ProcessingFeature, signal: InputSignal): Support = when {
        feature == ProcessingFeature.VOICE_ISOLATION -> Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        signal != InputSignal.AUTO -> Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
        effects.isAvailable(feature) -> Support.Supported
        // The platform does not say what the communication source does by itself.
        else -> Support.Unknown
    }

    override fun signalSupport(signal: InputSignal): Support = when (signal) {
        InputSignal.AUTO, InputSignal.SPEECH, InputSignal.STANDARD -> Support.Supported
        // Declared by the device, or there is no raw signal to open.
        InputSignal.RAW ->
            if (unprocessedSupported()) Support.Supported else Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
    }

    override fun source(request: ProcessingRequest, signal: InputSignal): Int = when {
        signal == InputSignal.RAW -> MediaRecorder.AudioSource.UNPROCESSED
        signal == InputSignal.SPEECH -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        signal == InputSignal.STANDARD -> MediaRecorder.AudioSource.MIC
        communication(request) -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
        requested(request).isNotEmpty() -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        unprocessedSupported() -> MediaRecorder.AudioSource.UNPROCESSED
        else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
    }

    override fun attach(sessionId: Int, request: ProcessingRequest, source: Int): AttachedProcessing {
        val held: MutableList<EffectHandle> = mutableListOf()
        val applied: Map<ProcessingFeature, Applied> = EFFECT_FEATURES.associateWith { feature ->
            val wanted: Boolean = feature in requested(request)
            val unclaimed: Applied = if (carries(source, feature)) Applied.UNKNOWN else Applied.OFF
            // Only the communication source inserts an effect that was not asked for.
            if (!wanted && source != MediaRecorder.AudioSource.VOICE_COMMUNICATION) return@associateWith unclaimed
            val handle: EffectHandle = effects.create(feature, sessionId)
                ?: return@associateWith if (wanted) Applied.UNKNOWN else unclaimed
            held.add(handle)
            handle.setEnabled(wanted)
            when (handle.enabled) {
                true -> Applied.ON
                // A disabled effect says nothing about what the vendor does below it.
                false -> unclaimed
                null -> Applied.UNKNOWN
            }
        }
        return object : AttachedProcessing {
            override val applied: AppliedProcessing = AppliedProcessing(
                noiseSuppression = applied.getValue(ProcessingFeature.NOISE_SUPPRESSION),
                echoCancellation = applied.getValue(ProcessingFeature.ECHO_CANCELLATION),
                gainControl = applied.getValue(ProcessingFeature.GAIN_CONTROL),
                voiceIsolation = Applied.OFF,
                systemMicrophoneMode = null,
            )

            override fun release() {
                held.forEach { it.release() }
                held.clear()
            }
        }
    }

    private fun requested(request: ProcessingRequest): List<ProcessingFeature> = buildList {
        if (request.noiseSuppression == Toggle.ON) add(ProcessingFeature.NOISE_SUPPRESSION)
        if (request.echoCancellation == Toggle.ON) add(ProcessingFeature.ECHO_CANCELLATION)
        if (request.gainControl == Toggle.ON) add(ProcessingFeature.GAIN_CONTROL)
    }

    /** Whether audio of [source] may be processed for [feature] without the library asking for it. */
    private fun carries(source: Int, feature: ProcessingFeature): Boolean = when (source) {
        MediaRecorder.AudioSource.UNPROCESSED -> false
        // The compatibility definition rules out noise suppression and gain control, not echo cancellation.
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> feature == ProcessingFeature.ECHO_CANCELLATION
        else -> true
    }

    private fun communication(request: ProcessingRequest): Boolean =
        request.noiseSuppression == Toggle.ON || request.echoCancellation == Toggle.ON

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
