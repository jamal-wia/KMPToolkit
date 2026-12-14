package io.github.jamal_wia.kmptoolkit.audio.player.live

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The format of the samples written to a [LiveAudioPlayer].
 *
 * @throws IllegalArgumentException when [sampleRate] is not in 8000..192000 or [channelCount] not in 1..8.
 * @since 8.0.0
 */
public class LiveAudioFormat(
    public val sampleRate: Int,
    public val channelCount: Int,
) {
    init {
        require(sampleRate in 8_000..192_000) { "sampleRate must be in 8000..192000, was $sampleRate" }
        require(channelCount in 1..8) { "channelCount must be in 1..8, was $channelCount" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is LiveAudioFormat && sampleRate == other.sampleRate &&
            channelCount == other.channelCount

    override fun hashCode(): Int = 31 * sampleRate + channelCount

    override fun toString(): String = "LiveAudioFormat(sampleRate=$sampleRate, channelCount=$channelCount)"
}

/**
 * Configuration of a [LiveAudioPlayer].
 *
 * @param bufferCapacity most audio that can be queued.
 * @param startThreshold audio queued before playback begins, not above [bufferCapacity].
 * @param volume 0..1.
 * @throws IllegalArgumentException when a value is out of range.
 * @since 8.0.0
 */
public class LivePlaybackConfig(
    public val format: LiveAudioFormat,
    public val bufferCapacity: Duration = 2.seconds,
    public val startThreshold: Duration = 100.milliseconds,
    public val usage: LivePlaybackUsage = LivePlaybackUsage.MEDIA,
    public val underrun: UnderrunPolicy = UnderrunPolicy.PLAY_SILENCE,
    public val volume: Float = 1f,
) {
    init {
        require(bufferCapacity > Duration.ZERO) { "bufferCapacity must be positive, was $bufferCapacity" }
        require(startThreshold >= Duration.ZERO && startThreshold <= bufferCapacity) {
            "startThreshold must be in 0..bufferCapacity, was $startThreshold"
        }
        require(volume in 0f..1f) { "volume must be in 0..1, was $volume" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is LivePlaybackConfig && format == other.format &&
            bufferCapacity == other.bufferCapacity && startThreshold == other.startThreshold &&
            usage == other.usage && underrun == other.underrun && volume.equals(other.volume)

    override fun hashCode(): Int = listOf(format, bufferCapacity, startThreshold, usage, underrun, volume).hashCode()

    override fun toString(): String =
        "LivePlaybackConfig(format=$format, bufferCapacity=$bufferCapacity, startThreshold=$startThreshold, " +
            "usage=$usage, underrun=$underrun, volume=$volume)"
}

/**
 * What the playback is for. [VoiceCommunication] takes part in the platform's echo cancellation.
 *
 * @since 8.0.0
 */
public enum class LivePlaybackUsage { MEDIA, VOICE_COMMUNICATION }

/**
 * What happens when the queue runs dry.
 *
 * @since 8.0.0
 */
public enum class UnderrunPolicy { PLAY_SILENCE, PAUSE_UNTIL_THRESHOLD }
