package io.github.jamal_wia.kmptoolkit.audio.recorder

/**
 * Which signal of the microphone a recording takes, as a request. The library never swaps an explicit choice for
 * another one: what cannot be honoured is refused with [RecorderError.UnsupportedCaptureOption]
 * ([CaptureOption.INPUT_SIGNAL]), and [SupportReport.inputSignals] answers in advance. [ActualInput.signal] tells
 * which signal really opens.
 *
 * [RAW], [SPEECH] and [STANDARD] choose the signal exactly and layer nothing on top of it, so a [ProcessingRequest] feature asked
 * with [Toggle.ON] next to them (echo cancellation, noise suppression, gain control) is refused with
 * [RecorderError.UnsupportedProcessing]; a feature asked with [Toggle.IF_AVAILABLE] is left off instead. Features
 * that need another signal belong with [AUTO].
 *
 * @since 8.0.0
 */
public enum class InputSignal {
    /**
     * The library picks. With no processing asked this is the least processed signal the platform declares (on
     * Android `UNPROCESSED` where the device declares it); with echo cancellation or noise suppression it is the
     * call-tuned signal. It may fall back to the speech signal when the least processed one cannot be opened, and
     * then [ActualInput.signal] says [ActualSignal.SPEECH], never [ActualSignal.RAW].
     */
    AUTO,

    /**
     * No platform processing in the signal path: the plain microphone, for measurement, music and analysis. Refused
     * where the platform has no such signal.
     */
    RAW,

    /**
     * The signal the platform tunes for speech recognition: no noise suppression and no gain control, but
     * otherwise the platform's own voice tuning (Android `VOICE_RECOGNITION`). Android only: refused on iOS, macOS and
     * desktop, which have no such signal. [RAW] is the explicit choice that works on Android (where the device declares
     * it) and on iOS and macOS; use [AUTO] where an app must run everywhere.
     */
    SPEECH,

    /**
     * The platform's plain default microphone signal (not what a request asks by default, which is [AUTO]), with whatever tuning and level the device maker gives it:
     * Android `MediaRecorder.AudioSource.MIC`, the iOS audio session mode `default` (refused when the app manages the
     * session itself), on desktop the default line, which is all desktop records. It is what releases before 8.0.0
     * recorded, on Android.
     *
     * @since 8.0.0
     */
    STANDARD,
}

/**
 * The signal of the microphone that really records, as reported in [ActualInput.signal].
 *
 * @since 8.0.0
 */
public enum class ActualSignal {
    /** No platform processing in the path (Android `UNPROCESSED`; an iOS session in measurement mode). */
    RAW,

    /** The signal tuned for speech recognition (Android `VOICE_RECOGNITION`). */
    SPEECH,

    /** The call-tuned signal (Android `VOICE_COMMUNICATION`; an iOS session in voice-chat mode). */
    COMMUNICATION,

    /**
     * The plain system default, with no named tuning: Android `MIC`, an iOS session in the `default` mode, and what
     * desktop platforms record.
     */
    STANDARD,

    /**
     * The platform does not tell, or the input is no microphone (device audio, a broadcast), or the audio session
     * belongs to the app.
     */
    UNKNOWN,
}
