package io.github.jamal_wia.kmptoolkit.audio.recorder

/**
 * What is recorded. Built through the functions of the companion; platform-specific sources come from platform
 * extension functions.
 *
 * @since 8.0.0
 */
public abstract class AudioSources internal constructor() {
    /** The microphone selection; null when no microphone is recorded. */
    public val microphoneInput: InputSelection?
        get() = when (this) {
            is MicrophoneSources -> input
            is CombinedSources -> microphone.input
            else -> null
        }

    /**
     * Whose device audio is recorded; null without device audio and for platform sources (a projection, a broadcast),
     * which carry no scope.
     */
    public val deviceAudioScope: DeviceAudioScope?
        get() = when (this) {
            is ScopedDeviceSources -> scope
            is CombinedSources -> deviceAudio.deviceAudioScope
            else -> null
        }

    /** How microphone and device audio are combined; null for a single source. */
    public val layout: TrackLayout?
        get() = (this as? CombinedSources)?.combinedLayout

    public companion object {
        /** The microphone through [input]; the system chooses by default. */
        public fun microphone(input: InputSelection = InputSelection.SystemDefault): AudioSources =
            MicrophoneSources(input)

        /** The device's own output as far as the platform allows; [scope] says whose audio. */
        public fun deviceAudio(scope: DeviceAudioScope): AudioSources = ScopedDeviceSources(scope)

        /**
         * Microphone and device audio together.
         *
         * @throws IllegalArgumentException when [microphone] is not a microphone source or [deviceAudio] is not a
         *   device-audio source.
         */
        public fun combined(
            microphone: AudioSources,
            deviceAudio: AudioSources,
            layout: TrackLayout,
        ): AudioSources {
            require(microphone is MicrophoneSources) { "microphone must come from AudioSources.microphone()" }
            require(deviceAudio is DeviceSources) { "deviceAudio must be a device-audio source" }
            return CombinedSources(microphone, deviceAudio, layout)
        }
    }
}

internal class MicrophoneSources(val input: InputSelection) : AudioSources() {
    override fun equals(other: Any?): Boolean = other is MicrophoneSources && input == other.input
    override fun hashCode(): Int = input.hashCode()
    override fun toString(): String = "AudioSources.microphone($input)"
}

/** Base of every source that carries what the device plays. */
internal abstract class DeviceSources : AudioSources()

internal class ScopedDeviceSources(val scope: DeviceAudioScope) : DeviceSources() {
    override fun equals(other: Any?): Boolean = other is ScopedDeviceSources && scope == other.scope
    override fun hashCode(): Int = scope.hashCode()
    override fun toString(): String = "AudioSources.deviceAudio($scope)"
}

internal class CombinedSources(
    val microphone: MicrophoneSources,
    val deviceAudio: DeviceSources,
    val combinedLayout: TrackLayout,
) : AudioSources() {
    override fun equals(other: Any?): Boolean =
        other is CombinedSources && microphone == other.microphone && deviceAudio == other.deviceAudio &&
            combinedLayout == other.combinedLayout

    override fun hashCode(): Int =
        31 * (31 * microphone.hashCode() + deviceAudio.hashCode()) + combinedLayout.hashCode()

    override fun toString(): String = "AudioSources.combined($microphone, $deviceAudio, $combinedLayout)"
}

/**
 * Whose output is captured.
 *
 * @since 8.0.0
 */
public abstract class DeviceAudioScope internal constructor() {
    /**
     * Everything the system plays that the platform lets an app capture, which differs:
     * - Android: the media, game and unclassified playback of every app that allows capture, this one included;
     *   calls, notifications and apps that opted out are absent.
     * - iOS: not available to a recording in the app; what a broadcast extension receives is a source of its own.
     * - macOS: the sound of every process except this app (native host, JDK 22+).
     * - Windows: what the default output plays, this app included (native host, JDK 22+).
     * - Linux: what the default output plays, this app included (native host, JDK 22+, PulseAudio or PipeWire).
     *
     * On Java Sound no desktop captures device audio.
     */
    public object System : DeviceAudioScope() {
        override fun toString(): String = "DeviceAudioScope.System"
    }

    /** Only this app's own output. */
    public object ThisApp : DeviceAudioScope() {
        override fun toString(): String = "DeviceAudioScope.ThisApp"
    }

    /**
     * One process tree (desktop: Windows 10 build 20348 and newer, macOS 14.2 and newer). Windows captures a process
     * only with its children, so [includeChildren] `false` is answered as unsupported there.
     *
     * @throws IllegalArgumentException when [processId] is not positive.
     */
    public class Process(public val processId: Long, public val includeChildren: Boolean = true) : DeviceAudioScope() {
        init {
            require(processId > 0) { "processId must be positive, was $processId" }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is Process && processId == other.processId &&
                includeChildren == other.includeChildren

        override fun hashCode(): Int = 31 * processId.hashCode() + includeChildren.hashCode()

        override fun toString(): String =
            "DeviceAudioScope.Process(processId=$processId, includeChildren=$includeChildren)"
    }
}

/**
 * How combined sources reach the outputs.
 *
 * @since 8.0.0
 */
public sealed interface TrackLayout {
    /**
     * Each source is its own track: chunks carry [AudioChunk.track], file outputs write one file per track. With
     * capture timestamps from both engines the tracks share one time line, the later one preceded by silence.
     */
    public data object Separate : TrackLayout

    /**
     * One mix: microphone * [microphoneGain] + device * [deviceGain], clamped.
     *
     * @throws IllegalArgumentException when a gain is outside 0..4.
     */
    public class Mixed(
        public val microphoneGain: Float = 1f,
        public val deviceGain: Float = 1f,
    ) : TrackLayout {
        init {
            require(microphoneGain in 0f..4f) { "microphoneGain must be in 0..4, was $microphoneGain" }
            require(deviceGain in 0f..4f) { "deviceGain must be in 0..4, was $deviceGain" }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is Mixed && microphoneGain.equals(other.microphoneGain) &&
                deviceGain.equals(other.deviceGain)

        override fun hashCode(): Int = 31 * microphoneGain.hashCode() + deviceGain.hashCode()

        override fun toString(): String =
            "TrackLayout.Mixed(microphoneGain=$microphoneGain, deviceGain=$deviceGain)"
    }
}
