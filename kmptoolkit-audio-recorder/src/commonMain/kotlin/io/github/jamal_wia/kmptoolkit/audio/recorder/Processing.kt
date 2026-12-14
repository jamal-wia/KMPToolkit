package io.github.jamal_wia.kmptoolkit.audio.recorder

/**
 * Platform processing to apply to the input. Everything is off by default. A feature asked with [Toggle.On] that a
 * platform cannot give is answered as unsupported and never replaced by something else; one asked with
 * [Toggle.IfAvailable] is left off instead, and [AudioRecorder.processing] tells what is applied.
 *
 * @since 8.0.0
 */
public class ProcessingRequest(
    public val noiseSuppression: Toggle = Toggle.Off,
    public val echoCancellation: Toggle = Toggle.Off,
    public val gainControl: Toggle = Toggle.Off,
    public val voiceIsolation: Toggle = Toggle.Off,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is ProcessingRequest &&
            noiseSuppression == other.noiseSuppression &&
            echoCancellation == other.echoCancellation &&
            gainControl == other.gainControl &&
            voiceIsolation == other.voiceIsolation

    override fun hashCode(): Int {
        var result: Int = noiseSuppression.hashCode()
        result = 31 * result + echoCancellation.hashCode()
        result = 31 * result + gainControl.hashCode()
        return 31 * result + voiceIsolation.hashCode()
    }

    override fun toString(): String =
        "ProcessingRequest(noiseSuppression=$noiseSuppression, echoCancellation=$echoCancellation, " +
            "gainControl=$gainControl, voiceIsolation=$voiceIsolation)"

    public companion object {
        /** No processing. */
        public val Off: ProcessingRequest = ProcessingRequest()

        /**
         * Noise suppression, echo cancellation and gain control, for two-way conversation, each where the platform
         * has it ([Toggle.IfAvailable]): never refused for a missing feature.
         */
        public val VoiceCommunication: ProcessingRequest = ProcessingRequest(
            noiseSuppression = Toggle.IfAvailable,
            echoCancellation = Toggle.IfAvailable,
            gainControl = Toggle.IfAvailable,
        )

        /** [VoiceCommunication] that a platform without one of the three features refuses. */
        public val VoiceCommunicationStrict: ProcessingRequest = ProcessingRequest(
            noiseSuppression = Toggle.On,
            echoCancellation = Toggle.On,
            gainControl = Toggle.On,
        )
    }
}

/**
 * Whether a processing feature is asked for.
 *
 * @since 8.0.0
 */
public enum class Toggle {
    Off,

    /** Required: a platform that cannot give it refuses the request. */
    On,

    /**
     * Applied where the platform can, left off where it cannot. Where features come only together (noise
     * suppression and echo cancellation on iOS and macOS, gain control only with both), the largest set the
     * platform offers among those asked is applied.
     */
    IfAvailable,
}

/**
 * What is applied, per feature.
 *
 * @param systemMicrophoneMode the mode the user chose in the iOS system picker; null where none exists.
 * @since 8.0.0
 */
public class AppliedProcessing(
    public val noiseSuppression: Applied,
    public val echoCancellation: Applied,
    public val gainControl: Applied,
    public val voiceIsolation: Applied,
    public val systemMicrophoneMode: SystemMicrophoneMode?,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is AppliedProcessing &&
            noiseSuppression == other.noiseSuppression &&
            echoCancellation == other.echoCancellation &&
            gainControl == other.gainControl &&
            voiceIsolation == other.voiceIsolation &&
            systemMicrophoneMode == other.systemMicrophoneMode

    override fun hashCode(): Int {
        var result: Int = noiseSuppression.hashCode()
        result = 31 * result + echoCancellation.hashCode()
        result = 31 * result + gainControl.hashCode()
        result = 31 * result + voiceIsolation.hashCode()
        return 31 * result + (systemMicrophoneMode?.hashCode() ?: 0)
    }

    override fun toString(): String =
        "AppliedProcessing(noiseSuppression=$noiseSuppression, echoCancellation=$echoCancellation, " +
            "gainControl=$gainControl, voiceIsolation=$voiceIsolation, " +
            "systemMicrophoneMode=$systemMicrophoneMode)"
}

/**
 * Whether a feature is applied; [Unknown] means the platform does not tell.
 *
 * @since 8.0.0
 */
public enum class Applied { On, Off, Unknown }

/**
 * The iOS system microphone mode.
 *
 * @since 8.0.0
 */
public enum class SystemMicrophoneMode { Standard, VoiceIsolation, WideSpectrum, Unknown }
