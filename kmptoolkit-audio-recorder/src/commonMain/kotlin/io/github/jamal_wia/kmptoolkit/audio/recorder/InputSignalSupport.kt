package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode

/** The answer of a platform that offers no explicit signal: only [InputSignal.AUTO]. */
internal val NO_EXPLICIT_SIGNALS: Map<InputSignal, Support> = signalSupport(
    raw = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT)),
    speech = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT)),
    standard = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT)),
)

/** What a [SupportReport] says about the signals: [InputSignal.AUTO] is always supported. */
internal fun signalSupport(raw: Support, speech: Support, standard: Support): Map<InputSignal, Support> = mapOf(
    InputSignal.AUTO to Support.Supported,
    InputSignal.RAW to raw,
    InputSignal.SPEECH to speech,
    InputSignal.STANDARD to standard,
)

/** The first processing feature asked with [Toggle.ON], in the order of [ProcessingFeature]; null when none. */
internal fun ProcessingRequest.firstRequired(): ProcessingFeature? =
    ProcessingFeature.entries.firstOrNull { toggle(it) == Toggle.ON }

/**
 * The refusal of an explicit [InputSignal] next to processing: every signal but [InputSignal.AUTO] chooses the
 * signal exactly, so a feature that needs another signal or an effect on top of it cannot be given with them.
 */
internal fun explicitSignalProcessingRefusal(request: RecordingRequest): RecorderError? {
    if (request.inputSignal == InputSignal.AUTO) return null
    val feature: ProcessingFeature = request.processing.firstRequired() ?: return null
    return RecorderError.UnsupportedProcessing(feature, Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
}

/** [RecorderError.UnsupportedCaptureOption] for an explicit signal that [reason] says cannot be opened. */
internal fun inputSignalRefusal(reason: Unsupported): RecorderError =
    RecorderError.UnsupportedCaptureOption(CaptureOption.INPUT_SIGNAL, reason)
