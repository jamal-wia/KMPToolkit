package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a system interruption does to a recording.
 *
 * @since 8.0.0
 */
public enum class InterruptionPolicy { STOP, CONTINUE }

/**
 * What the loss of the input device does to a recording.
 *
 * @since 8.0.0
 */
public enum class DeviceLossPolicy { FOLLOW_SYSTEM, STOP }

/**
 * Where playback comes out of the device itself while a recording holds the microphone, when nothing is
 * connected to carry it.
 *
 * @since 8.0.0
 */
public enum class BuiltInOutput {
    /** The loudspeaker: what a two-way conversation or an assistant needs. */
    LOUDSPEAKER,

    /** The earpiece, for listening with the device at the ear. */
    EARPIECE,
}

/**
 * What the audio of other apps does while a recording holds the microphone.
 *
 * @since 8.0.0
 */
public enum class OtherAppsAudio {
    /** It is stopped (the system's usual behaviour for a recording). */
    STOP,

    /** It goes on, lowered. */
    DUCK,

    /** It goes on as it was, and may be heard by the microphone. */
    MIX,
}

/**
 * What playback does while this recording holds the microphone: an explicit wish of the app.
 *
 * A request without one ([RecordingRequest.playback] is null) leaves playback to the platform's own behaviour;
 * each platform's notes say what that is. A request with one is honoured or refused, never silently ignored:
 * [SupportReport.playback] answers in advance, `prepare` fails with [RecorderError.UnsupportedPlayback] where the
 * platform cannot do it, and with [RecorderError.StartRefused] ([StartRefusal.SESSION_REFUSED]) where the system
 * refuses to set it up. Where the sound actually goes is told by [PreparedRecording.output] and
 * [RecordingEvent.OutputChanged].
 *
 * A connected headset normally carries the playback, and a Bluetooth headset keeps its music quality unless the
 * input selection takes its microphone ([InputSelection.BluetoothHeadset]); with echo cancellation on, the system
 * may narrow the routes to those fit for a call, so check the reported output. [builtInOutput] matters only when
 * no headset is connected. Playback the device plays aloud is heard by the microphone unless echo cancellation is
 * on. Echo cancellation can lower other audio whatever is asked here.
 *
 * The suite's players in the app are never stopped by a recording. On Android a player of your own that handles
 * audio focus sees [OtherAppsAudio.STOP] and [OtherAppsAudio.DUCK] as another application's request.
 *
 * @since 8.0.0
 */
public class PlaybackPolicy(
    public val builtInOutput: BuiltInOutput = BuiltInOutput.LOUDSPEAKER,
    public val otherApps: OtherAppsAudio = OtherAppsAudio.STOP,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is PlaybackPolicy && builtInOutput == other.builtInOutput && otherApps == other.otherApps

    override fun hashCode(): Int = 31 * builtInOutput.hashCode() + otherApps.hashCode()

    override fun toString(): String = "PlaybackPolicy(builtInOutput=$builtInOutput, otherApps=$otherApps)"
}

/**
 * Where playback actually comes out while a recording holds the microphone.
 *
 * @since 8.0.0
 */
public enum class AudioOutputKind { SPEAKER, EARPIECE, WIRED, USB, BLUETOOTH, OTHER, UNKNOWN }

/**
 * What a pause does to the input.
 *
 * @since 8.0.0
 */
public enum class PauseBehavior { RELEASE_INPUT, KEEP_INPUT }

/**
 * When recording begins after start.
 *
 * @since 8.0.0
 */
public abstract class StartTrigger internal constructor() {
    /** At once. */
    public object Immediate : StartTrigger() {
        override fun toString(): String = "StartTrigger.Immediate"
    }

    /**
     * Once the level has stayed above [thresholdDbfs] for [hold], judged one level window at a time, so it fires
     * at the end of a window. The sound that fired it is recorded from its first frame; the pre-roll is what
     * precedes it.
     *
     * @throws IllegalArgumentException when [thresholdDbfs] is not finite or above 0, or [hold] is negative.
     */
    public class OnSound(
        public val thresholdDbfs: Float = -40f,
        public val hold: Duration = 100.milliseconds,
    ) : StartTrigger() {
        init {
            require(thresholdDbfs.isFinite() && thresholdDbfs <= 0f) {
                "thresholdDbfs must be finite and at most 0, was $thresholdDbfs"
            }
            require(hold >= Duration.ZERO) { "hold must not be negative, was $hold" }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is OnSound && thresholdDbfs.equals(other.thresholdDbfs) && hold == other.hold

        override fun hashCode(): Int = 31 * thresholdDbfs.hashCode() + hold.hashCode()

        override fun toString(): String = "StartTrigger.OnSound(thresholdDbfs=$thresholdDbfs, hold=$hold)"
    }
}

/**
 * Splitting of file outputs into parts. The live stream never splits.
 *
 * @param maxDuration longest part, at least 1 s.
 * @param maxBytes largest part, at least 64 KiB.
 * @throws IllegalArgumentException when both limits are null or one is below its floor.
 * @since 8.0.0
 */
public class SplitPolicy(
    public val maxDuration: Duration? = null,
    public val maxBytes: Long? = null,
) {
    init {
        require(maxDuration != null || maxBytes != null) { "at least one limit is required" }
        require(maxDuration == null || maxDuration >= 1.seconds) {
            "maxDuration must be at least 1s, was $maxDuration"
        }
        require(maxBytes == null || maxBytes >= 64L * 1024) { "maxBytes must be at least 65536, was $maxBytes" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is SplitPolicy && maxDuration == other.maxDuration && maxBytes == other.maxBytes

    override fun hashCode(): Int = 31 * (maxDuration?.hashCode() ?: 0) + (maxBytes?.hashCode() ?: 0)

    override fun toString(): String = "SplitPolicy(maxDuration=$maxDuration, maxBytes=$maxBytes)"
}

/**
 * Hearing yourself while recording.
 *
 * @param gain linear, not negative.
 * @param requireHeadphones refuse when the sound would come out of a speaker.
 * @throws IllegalArgumentException when [gain] is negative or not finite.
 * @since 8.0.0
 */
public class Monitoring(
    public val gain: Float = 1f,
    public val requireHeadphones: Boolean = true,
) {
    init {
        require(gain.isFinite() && gain >= 0f) { "gain must be finite and not negative, was $gain" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is Monitoring && gain.equals(other.gain) &&
            requireHeadphones == other.requireHeadphones

    override fun hashCode(): Int = 31 * gain.hashCode() + requireHeadphones.hashCode()

    override fun toString(): String = "Monitoring(gain=$gain, requireHeadphones=$requireHeadphones)"
}

/**
 * Level metering and silence detection.
 *
 * @param window length of one level reading, 1 ms..10 s.
 * @param floorDbfs the loudness shown as 0; negative.
 * @param silenceThresholdDbfs quieter than this counts as silence; at most 0.
 * @param silenceHold how long it has to stay quiet before silence is reported; not negative.
 * @throws IllegalArgumentException when a value is out of range.
 * @since 8.0.0
 */
public class LevelSettings(
    public val window: Duration = 50.milliseconds,
    public val floorDbfs: Float = -50f,
    public val silenceThresholdDbfs: Float = -50f,
    public val silenceHold: Duration = 1.seconds,
) {
    init {
        require(window >= 1.milliseconds && window <= 10.seconds) { "window must be in 1ms..10s, was $window" }
        require(floorDbfs.isFinite() && floorDbfs < 0f) { "floorDbfs must be finite and negative, was $floorDbfs" }
        require(silenceThresholdDbfs.isFinite() && silenceThresholdDbfs <= 0f) {
            "silenceThresholdDbfs must be finite and at most 0, was $silenceThresholdDbfs"
        }
        require(silenceHold >= Duration.ZERO) { "silenceHold must not be negative, was $silenceHold" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is LevelSettings && window == other.window && floorDbfs.equals(other.floorDbfs) &&
            silenceThresholdDbfs.equals(other.silenceThresholdDbfs) && silenceHold == other.silenceHold

    override fun hashCode(): Int {
        var result: Int = window.hashCode()
        result = 31 * result + floorDbfs.hashCode()
        result = 31 * result + silenceThresholdDbfs.hashCode()
        return 31 * result + silenceHold.hashCode()
    }

    override fun toString(): String =
        "LevelSettings(window=$window, floorDbfs=$floorDbfs, silenceThresholdDbfs=$silenceThresholdDbfs, " +
            "silenceHold=$silenceHold)"
}
