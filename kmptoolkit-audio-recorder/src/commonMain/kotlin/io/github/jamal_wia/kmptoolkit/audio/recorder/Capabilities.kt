package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode

/**
 * An answer given in advance.
 *
 * @since 8.0.0
 */
public sealed interface Support {
    public data object Supported : Support

    public data class No(public val reason: Unsupported) : Support

    /** The platform does not tell before trying. */
    public data object Unknown : Support
}

/**
 * What of a request the platform can do.
 *
 * @param silenceReporting whether the platform tells when it silences the input.
 * @param captureTimestamps whether chunks carry a capture time.
 * @param playback whether the request's [PlaybackPolicy] can be honoured; a platform that does not apply
 *   policies answers [Support.No], which is the default.
 * @param privacySensitive whether [RecordingRequest.privacySensitive] can be asked for this request; [Support.No] is
 *   the default.
 * @param inputSignals whether each [InputSignal] can be honoured for this request: [InputSignal.AUTO] is always
 *   [Support.Supported]; [InputSignal.RAW], [InputSignal.SPEECH] and [InputSignal.STANDARD] are [Support.No] where the platform has no such
 *   signal (the default). The answer is about the signal itself; a processing feature asked next to an explicit one is
 *   answered in [processing].
 * @since 8.0.0
 */
public class SupportReport(
    public val format: Support,
    public val sources: Support,
    public val processing: Map<ProcessingFeature, Support>,
    public val codecs: Map<OutputId, Support>,
    public val input: Support,
    public val monitoring: Support,
    public val pauseKeepInput: Support,
    public val silenceReporting: Support,
    public val captureTimestamps: Support,
    public val playback: Support = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT)),
    public val privacySensitive: Support = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT)),
    public val inputSignals: Map<InputSignal, Support> = NO_EXPLICIT_SIGNALS,
) {
    private fun fields(): List<Any?> = listOf(
        format, sources, processing, codecs, input, monitoring, pauseKeepInput, silenceReporting, captureTimestamps,
        playback, privacySensitive, inputSignals,
    )

    override fun equals(other: Any?): Boolean =
        this === other || other is SupportReport && fields() == other.fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String =
        "SupportReport(format=$format, sources=$sources, processing=$processing, codecs=$codecs, input=$input, " +
            "monitoring=$monitoring, pauseKeepInput=$pauseKeepInput, silenceReporting=$silenceReporting, " +
            "captureTimestamps=$captureTimestamps, playback=$playback, privacySensitive=$privacySensitive, " +
            "inputSignals=$inputSignals)"
}
