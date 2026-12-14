package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The format every output of a recording receives.
 *
 * @param sampleRate frames per second, 8000..192000.
 * @param channelCount 1..8.
 * @param sampleFormat the precision the audio is quantised to, exactly once, before any output sees it.
 * @param rateConversion who may convert when the platform cannot deliver [sampleRate]. By default the library
 *   resamples and [ActualFormat.resampledFrom] says from which rate, so that one request works on every device.
 * @param chunkDuration length of one [AudioChunk], 1 ms..1 s; a chunk holds round(sampleRate * chunkDuration) frames.
 * @throws IllegalArgumentException when a value is out of range.
 * @since 8.0.0
 */
public class CaptureFormat(
    public val sampleRate: Int = 48_000,
    public val channelCount: Int = 1,
    public val sampleFormat: SampleFormat = SampleFormat.FLOAT32,
    public val rateConversion: RateConversion = RateConversion.ALLOW_LIBRARY_RESAMPLER,
    public val chunkDuration: Duration = 100.milliseconds,
) {
    init {
        require(sampleRate in 8_000..192_000) { "sampleRate must be in 8000..192000, was $sampleRate" }
        require(channelCount in 1..8) { "channelCount must be in 1..8, was $channelCount" }
        require(chunkDuration >= 1.milliseconds && chunkDuration <= 1.seconds) {
            "chunkDuration must be in 1ms..1s, was $chunkDuration"
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is CaptureFormat &&
            sampleRate == other.sampleRate &&
            channelCount == other.channelCount &&
            sampleFormat == other.sampleFormat &&
            rateConversion == other.rateConversion &&
            chunkDuration == other.chunkDuration

    override fun hashCode(): Int {
        var result: Int = sampleRate
        result = 31 * result + channelCount
        result = 31 * result + sampleFormat.hashCode()
        result = 31 * result + rateConversion.hashCode()
        return 31 * result + chunkDuration.hashCode()
    }

    override fun toString(): String =
        "CaptureFormat(sampleRate=$sampleRate, channelCount=$channelCount, sampleFormat=$sampleFormat, " +
            "rateConversion=$rateConversion, chunkDuration=$chunkDuration)"
}

/**
 * Sample precision of a recording.
 *
 * @since 8.0.0
 */
public enum class SampleFormat { INT16, INT24, FLOAT32 }

/**
 * Who may change the sample rate.
 *
 * @since 8.0.0
 */
public enum class RateConversion {
    /**
     * Strict: the library does not convert, a rate the platform cannot deliver is an unsupported format. The
     * platform's own converter may still run; [ActualFormat.deviceSampleRate] reports the hardware rate where the
     * platform tells it.
     */
    PLATFORM_ONLY,

    /** The default: the library resamples where the platform cannot, and [ActualFormat.resampledFrom] says so. */
    ALLOW_LIBRARY_RESAMPLER,
}

/**
 * What is really delivered and what the hardware runs at.
 *
 * @param requested the format the request asked for.
 * @param deviceSampleRate hardware rate, or null when the platform does not tell.
 * @param deviceChannelCount channel count of the source, or null when the platform does not tell. Where it differs
 *   from the requested one the library converts: many channels to one by averaging, one to many by copying.
 * @param capturePrecision what the platform delivered before quantisation.
 * @param resampledFrom the rate the library resampled from, or null when it did not resample.
 * @since 8.0.0
 */
public class ActualFormat(
    public val requested: CaptureFormat,
    public val deviceSampleRate: Int?,
    public val deviceChannelCount: Int?,
    public val capturePrecision: CapturePrecision,
    public val resampledFrom: Int?,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is ActualFormat &&
            requested == other.requested &&
            deviceSampleRate == other.deviceSampleRate &&
            deviceChannelCount == other.deviceChannelCount &&
            capturePrecision == other.capturePrecision &&
            resampledFrom == other.resampledFrom

    override fun hashCode(): Int {
        var result: Int = requested.hashCode()
        result = 31 * result + (deviceSampleRate ?: 0)
        result = 31 * result + (deviceChannelCount ?: 0)
        result = 31 * result + capturePrecision.hashCode()
        return 31 * result + (resampledFrom ?: 0)
    }

    override fun toString(): String =
        "ActualFormat(requested=$requested, deviceSampleRate=$deviceSampleRate, " +
            "deviceChannelCount=$deviceChannelCount, capturePrecision=$capturePrecision, " +
            "resampledFrom=$resampledFrom)"
}

/**
 * Precision of the samples the platform handed over.
 *
 * @since 8.0.0
 */
public enum class CapturePrecision { INT16, INT24, INT32, FLOAT32, UNKNOWN }
