package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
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
 * @param otherApps what starting the player asks of other apps' audio, or null to follow [usage]: media stops it for
 *   good, a conversation pauses it for a while. Android and iOS have the choice between all values (iOS only while the
 *   library manages the audio session); where a value cannot be followed, `start` fails with
 *   [LivePlaybackError.UnsupportedOtherApps]. With [OtherAppsAudio.MIX] Android asks the system for nothing, so a phone
 *   call is not reported as an interruption there; iOS reports it all the same. The suite's recorder and players of one
 *   app share the request and never take it from each other.
 * @param builtInOutput where a [LivePlaybackUsage.VOICE_COMMUNICATION] player is heard when no headset is connected.
 *   While the suite's recorder holds the microphone, its `PlaybackPolicy` decides instead. [BuiltInOutput.EARPIECE]
 *   needs that usage, a device with an earpiece, and on iOS a library-managed audio session; otherwise `start` fails
 *   with [LivePlaybackError.UnsupportedOutput].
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
    public val otherApps: OtherAppsAudio? = null,
    public val builtInOutput: BuiltInOutput = BuiltInOutput.LOUDSPEAKER,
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
            usage == other.usage && underrun == other.underrun && volume.equals(other.volume) &&
            otherApps == other.otherApps && builtInOutput == other.builtInOutput

    override fun hashCode(): Int =
        listOf(format, bufferCapacity, startThreshold, usage, underrun, volume, otherApps, builtInOutput).hashCode()

    override fun toString(): String =
        "LivePlaybackConfig(format=$format, bufferCapacity=$bufferCapacity, startThreshold=$startThreshold, " +
            "usage=$usage, underrun=$underrun, volume=$volume, otherApps=$otherApps, builtInOutput=$builtInOutput)"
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
