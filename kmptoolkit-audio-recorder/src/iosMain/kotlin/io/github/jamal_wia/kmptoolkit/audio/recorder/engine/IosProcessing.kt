@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.SystemMicrophoneMode
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/**
 * What the request asks of iOS voice processing. Echo cancellation and noise suppression are one switch, and
 * gain control exists only inside it.
 */
internal class IosProcessingPlan(
    val voiceProcessing: Boolean,
    val gainControl: Boolean,
    /** The features that cannot be given, with why; empty when the request can be applied as asked. */
    val refusals: Map<ProcessingFeature, Unsupported>,
)

internal fun iosProcessingPlan(request: ProcessingRequest): IosProcessingPlan {
    val echo: Boolean = request.echoCancellation == Toggle.ON
    val noise: Boolean = request.noiseSuppression == Toggle.ON
    val gain: Boolean = request.gainControl == Toggle.ON
    val refusals: MutableMap<ProcessingFeature, Unsupported> = mutableMapOf()
    val notOffered = Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED)
    if (echo && !noise) refusals[ProcessingFeature.ECHO_CANCELLATION] = notOffered
    if (noise && !echo) refusals[ProcessingFeature.NOISE_SUPPRESSION] = notOffered
    if (gain && !(echo && noise)) refusals[ProcessingFeature.GAIN_CONTROL] = notOffered
    // Only the user switches voice isolation, through the system microphone-mode picker.
    if (request.voiceIsolation == Toggle.ON) {
        refusals[ProcessingFeature.VOICE_ISOLATION] = Unsupported(UnsupportedCode.PLATFORM_CANNOT)
    }
    return IosProcessingPlan(voiceProcessing = echo && noise, gainControl = gain, refusals = refusals)
}

/** The read-back of what runs: [voiceProcessing] and [gainControl] as the input node reports them. */
internal fun iosAppliedProcessing(
    voiceProcessing: Boolean,
    gainControl: Boolean,
    microphoneMode: SystemMicrophoneMode?,
): AppliedProcessing {
    val voice: Applied = if (voiceProcessing) Applied.ON else Applied.OFF
    return AppliedProcessing(
        noiseSuppression = voice,
        echoCancellation = voice,
        gainControl = if (voiceProcessing && gainControl) Applied.ON else Applied.OFF,
        // The system applies a microphone mode only to voice-processing audio, whatever mode it says is chosen.
        voiceIsolation = when {
            !voiceProcessing -> Applied.OFF
            microphoneMode == SystemMicrophoneMode.VOICE_ISOLATION -> Applied.ON
            microphoneMode == SystemMicrophoneMode.UNKNOWN -> Applied.UNKNOWN
            else -> Applied.OFF
        },
        systemMicrophoneMode = microphoneMode,
    )
}
