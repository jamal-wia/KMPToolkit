package io.github.jamal_wia.kmptoolkit.audio.recorder.wav

import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat

/**
 * Layout of interleaved PCM: [sampleRate] frames per second, [channelCount] samples per frame.
 *
 * @throws IllegalArgumentException when [sampleRate] is not in 1..768000 or [channelCount] is not in 1..8.
 * @since 8.0.0
 */
public class PcmFormat(
    public val sampleRate: Int,
    public val channelCount: Int,
    public val sampleFormat: SampleFormat,
) {
    init {
        require(sampleRate in 1..768_000) { "sampleRate must be in 1..768000, was $sampleRate" }
        require(channelCount in 1..8) { "channelCount must be in 1..8, was $channelCount" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is PcmFormat &&
            sampleRate == other.sampleRate &&
            channelCount == other.channelCount &&
            sampleFormat == other.sampleFormat

    override fun hashCode(): Int = 31 * (31 * sampleRate + channelCount) + sampleFormat.hashCode()

    override fun toString(): String =
        "PcmFormat(sampleRate=$sampleRate, channelCount=$channelCount, sampleFormat=$sampleFormat)"
}
