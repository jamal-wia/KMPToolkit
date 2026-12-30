package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported

/**
 * Why an [AudioRecorder] operation failed.
 *
 * These are typed causes, not messages: nothing here is meant to be shown to a user. Mapping a
 * cause onto copy in the right language is the consuming app's job — see
 * `docs/01-architecture.md`.
 */
public sealed interface RecorderError {

    /**
     * `RECORD_AUDIO` is not granted. The library never requests it; ask for it in your own
     * permission flow and call [AudioRecorder.prepare] again once the user has granted it.
     */
    public data object PermissionDenied : RecorderError

    /**
     * [operation] is not legal in [state]. See the transition table on [AudioRecorder]. The
     * recorder's state is unchanged — this failure is inert.
     *
     * Usually a wiring bug, but not always: while the system's event is being finalized, `start`,
     * `pause` and `resume` are refused with the state that is still published, and a moment later
     * [state] moves to [RecorderState.Interrupted] or [RecorderState.Failed].
     */
    public data class IllegalState(
        public val state: RecorderState,
        public val operation: RecorderOperation,
    ) : RecorderError

    /**
     * [AudioRecorder.release] has already been called, so [operation] can never succeed on this
     * instance. Construct a new recorder.
     */
    public data class AlreadyReleased(public val operation: RecorderOperation) : RecorderError

    /**
     * The output directory could not be created, or exists but cannot be written to — a path
     * outside the app sandbox, a revoked scoped-storage grant, or a read-only volume.
     */
    public data class DirectoryNotWritable(
        public val path: String,
        public val cause: Throwable? = null,
    ) : RecorderError

    /**
     * The volume holding the output path has less than [requiredBytes] free, so recording would
     * fail partway through with a truncated file. Checked before the microphone is touched.
     *
     * @param availableBytes free space the platform reported, or `-1` if it could not be
     *   determined.
     */
    public data class InsufficientStorage(
        public val path: String,
        public val requiredBytes: Long,
        public val availableBytes: Long,
    ) : RecorderError

    /**
     * The requested [requested] format cannot be delivered; [reason] says why.
     *
     * @since 8.0.0
     */
    public data class UnsupportedFormat(
        public val requested: CaptureFormat,
        public val reason: Unsupported,
    ) : RecorderError

    /**
     * The platform rejected [operation]. [cause] is the underlying exception where the platform gave one,
     * `null` when it reports failure without throwing.
     *
     * This is always the result of a call *you* made. A recording the system ends on its own — the
     * microphone taken by a phone call, the media server dying — is reported through
     * [RecorderState.Interrupted], never
     * through this case. See `docs/kmptoolkit-audio-recorder/05-platform-notes.md`.
     */
    public data class EngineFailure(
        public val operation: RecorderOperation,
        public val cause: Throwable? = null,
    ) : RecorderError

    /**
     * Another recording holds the microphone. [owner] is it, or null when another app does.
     *
     * @since 8.0.0
     */
    public data class MicrophoneBusy(public val owner: RecordingId?) : RecorderError

    /** The platform cannot apply a processing [feature] that was asked for. @since 8.0.0 */
    public data class UnsupportedProcessing(public val feature: ProcessingFeature, public val reason: Unsupported) :
        RecorderError

    /** The platform cannot record the requested sources. @since 8.0.0 */
    public data class UnsupportedSource(public val reason: Unsupported) : RecorderError

    /** The platform cannot encode [output]. @since 8.0.0 */
    public data class UnsupportedCodec(public val output: OutputId, public val reason: Unsupported) : RecorderError

    /** The input selection cannot be honoured. @since 8.0.0 */
    public data class InputUnavailable(public val reason: Unsupported?) : RecorderError

    /** An output could not be opened. @since 8.0.0 */
    public data class OutputOpenFailed(public val output: OutputId, public val error: OutputError) : RecorderError

    /** The platform cannot honour the request's [PlaybackPolicy]. @since 8.0.0 */
    public data class UnsupportedPlayback(public val reason: Unsupported) : RecorderError

    /** The platform cannot apply an option of the request. @since 8.0.0 */
    public data class UnsupportedCaptureOption(
        public val option: CaptureOption,
        public val reason: Unsupported,
    ) : RecorderError

    /** The system refused to start capturing. @since 8.0.0 */
    public data class StartRefused(public val reason: StartRefusal) : RecorderError
}

/** The operation an error refers to. Mirrors the methods of [AudioRecorder]. */
public enum class RecorderOperation {

    /** [AudioRecorder.prepare]. */
    PREPARE,

    /** [AudioRecorder.start]. */
    START,

    /** [AudioRecorder.pause]. */
    PAUSE,

    /** [AudioRecorder.resume]. */
    RESUME,

    /** [AudioRecorder.stop]. */
    STOP,

    /** [AudioRecorder.cancel]. */
    CANCEL,

    // No RELEASE entry: AudioRecorder.release() cannot fail, so no error ever refers to it.
}

/**
 * A processing feature, as named by errors and support reports.
 *
 * @since 8.0.0
 */
public enum class ProcessingFeature { NOISE_SUPPRESSION, ECHO_CANCELLATION, GAIN_CONTROL, VOICE_ISOLATION }

/**
 * A capture option of a request, as named by [RecorderError.UnsupportedCaptureOption].
 *
 * @since 8.0.0
 */
public enum class CaptureOption {
    PRIVACY_SENSITIVE,

    /** [RecordingRequest.inputSignal]: the explicit signal asked for cannot be opened. */
    INPUT_SIGNAL,

    /** [RecordingRequest.preferNoSystemAlertInterruptions]: iOS with an app-owned audio session. */
    NO_SYSTEM_ALERT_INTERRUPTIONS,
}

/**
 * Why the system refused to start capturing.
 *
 * @since 8.0.0
 *
 * No platform reports [BACKGROUND_RESTRICTED] today: Android silences a recording made from the background instead
 * of refusing it, which the recorder reports as silence.
 */
public enum class StartRefusal { BACKGROUND_RESTRICTED, SESSION_REFUSED, BUSY, UNKNOWN }
