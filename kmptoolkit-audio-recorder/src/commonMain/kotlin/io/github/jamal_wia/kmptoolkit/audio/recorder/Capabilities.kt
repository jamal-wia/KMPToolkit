package io.github.jamal_wia.kmptoolkit.audio.recorder

/**
 * Why something cannot be done.
 *
 * @param minimumPlatformVersion the version that would be enough, where one exists.
 * @since 8.0.0
 */
public class Unsupported(
    public val code: UnsupportedCode,
    public val minimumPlatformVersion: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is Unsupported && code == other.code &&
            minimumPlatformVersion == other.minimumPlatformVersion

    override fun hashCode(): Int = 31 * code.hashCode() + (minimumPlatformVersion?.hashCode() ?: 0)

    override fun toString(): String = "Unsupported(code=$code, minimumPlatformVersion=$minimumPlatformVersion)"
}

/**
 * Typed reason of [Unsupported].
 *
 * @since 8.0.0
 */
public enum class UnsupportedCode {
    PLATFORM_CANNOT,
    OS_VERSION_TOO_OLD,
    UNSUPPORTED_RUNTIME,
    HARDWARE_ABSENT,
    COMBINATION_NOT_OFFERED,
    NOT_PERMITTED_BY_SOURCE_APP,
    OPTIONAL_MODULE_MISSING,
}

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
) {
    private fun fields(): List<Any?> = listOf(
        format, sources, processing, codecs, input, monitoring, pauseKeepInput, silenceReporting, captureTimestamps,
        playback,
    )

    override fun equals(other: Any?): Boolean =
        this === other || other is SupportReport && fields() == other.fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String =
        "SupportReport(format=$format, sources=$sources, processing=$processing, codecs=$codecs, input=$input, " +
            "monitoring=$monitoring, pauseKeepInput=$pauseKeepInput, silenceReporting=$silenceReporting, " +
            "captureTimestamps=$captureTimestamps, playback=$playback)"
}
