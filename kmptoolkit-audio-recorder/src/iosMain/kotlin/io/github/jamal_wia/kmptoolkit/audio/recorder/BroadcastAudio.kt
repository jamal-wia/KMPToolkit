package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The hand-over between a broadcast upload extension and its host app through an App Group container.
 *
 * @param appGroupIdentifier the App Group both targets belong to.
 * @param channelName distinguishes several channels of one group.
 * @param ringDuration how much audio the shared ring holds.
 * @throws IllegalArgumentException when a name is blank or [ringDuration] is not positive.
 * @since 8.0.0
 */
public class BroadcastAudioChannel(
    public val appGroupIdentifier: String,
    public val channelName: String = "kmptoolkit-audio",
    public val ringDuration: Duration = 10.seconds,
) {
    init {
        require(appGroupIdentifier.isNotBlank()) { "appGroupIdentifier must not be blank" }
        require(channelName.isNotBlank()) { "channelName must not be blank" }
        require(ringDuration > Duration.ZERO) { "ringDuration must be positive, was $ringDuration" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is BroadcastAudioChannel &&
            appGroupIdentifier == other.appGroupIdentifier &&
            channelName == other.channelName &&
            ringDuration == other.ringDuration

    override fun hashCode(): Int =
        31 * (31 * appGroupIdentifier.hashCode() + channelName.hashCode()) + ringDuration.hashCode()

    override fun toString(): String =
        "BroadcastAudioChannel(appGroupIdentifier=$appGroupIdentifier, channelName=$channelName, " +
            "ringDuration=$ringDuration)"
}

/**
 * Which audio of a broadcast is recorded.
 *
 * @since 8.0.0
 */
public enum class BroadcastTrack { APP_AUDIO, MICROPHONE, MIXED }

/**
 * Files the extension writes into the App Group by itself, for when the host app is not running.
 *
 * Each of [BroadcastTrack.APP_AUDIO] and [BroadcastTrack.MICROPHONE] gets its own files of 16-bit samples, at the rate
 * and channel count ReplayKit delivers:
 * `<App Group container>/<directoryName>/<channelName>-<app|mic>-<startMillis>_p<NN>.<wav|flac>`, where `startMillis`
 * is the epoch time the forwarder was created at and `NN` counts from 01, for WAV and FLAC files separately. A new
 * part starts when the format changes and when a WAV file is full. The files are protected with `CompleteUnlessOpen`. The app reads, moves and deletes
 * them; the library never does.
 *
 * @param wav write a WAV file per track.
 * @param flac write a FLAC file per track.
 * @param directoryName directory inside the App Group container.
 * @throws IllegalArgumentException when [directoryName] is blank.
 * @since 8.0.0
 */
public class BroadcastOutputs(
    public val wav: Boolean = false,
    public val flac: Boolean = false,
    public val directoryName: String = "broadcast",
) {
    init {
        require(directoryName.isNotBlank()) { "directoryName must not be blank" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is BroadcastOutputs && wav == other.wav && flac == other.flac &&
            directoryName == other.directoryName

    override fun hashCode(): Int = 31 * (31 * wav.hashCode() + flac.hashCode()) + directoryName.hashCode()

    override fun toString(): String = "BroadcastOutputs(wav=$wav, flac=$flac, directoryName=$directoryName)"
}

/**
 * The audio a broadcast upload extension forwards over [channel].
 *
 * @since 8.0.0
 */
public fun AudioSources.Companion.broadcastExtension(
    channel: BroadcastAudioChannel,
    track: BroadcastTrack,
): AudioSources = BroadcastDeviceSources(channel, track)

internal class BroadcastDeviceSources(
    val channel: BroadcastAudioChannel,
    val track: BroadcastTrack,
) : DeviceSources() {
    override fun equals(other: Any?): Boolean =
        other is BroadcastDeviceSources && channel == other.channel && track == other.track

    override fun hashCode(): Int = 31 * channel.hashCode() + track.hashCode()
    override fun toString(): String = "AudioSources.broadcastExtension($channel, $track)"
}
