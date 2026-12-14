package io.github.jamal_wia.kmptoolkit.audio.recorder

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
     * The requested [format] has no native encoder on this platform. Currently this is only
     * [AudioFormat.WAV] on Android — see `docs/kmptoolkit-audio-recorder/05-platform-notes.md` for
     * the support matrix.
     */
    public data class UnsupportedFormat(public val format: AudioFormat) : RecorderError

    /**
     * The platform recorder rejected [operation]. [cause] is the underlying exception where the
     * platform gave one — `null` when the platform API reports failure by returning `false` rather
     * than throwing, which `AVAudioRecorder` does.
     *
     * This is always the result of a call *you* made. A recording the system ends on its own — the
     * microphone taken by a phone call, the media server dying — is reported through
     * [RecorderState.Interrupted] (the file was finalized) or [RecordingLost] (it was not), never
     * through this case. See `docs/kmptoolkit-audio-recorder/05-platform-notes.md`.
     */
    public data class EngineFailure(
        public val operation: RecorderOperation,
        public val cause: Throwable? = null,
    ) : RecorderError

    /**
     * The recording was ended by the system for [reason] and the file could **not** be finalized.
     * [cause] is the finalize failure where there was one. Never the answer to one of your own
     * calls — see [EngineFailure] for those.
     *
     * The file is kept: [RecorderState.Failed.outputPath] names it. It may be unplayable — an
     * unfinalized MPEG-4 (M4A) file usually is, because its index is written at the end; an AAC
     * (ADTS) file usually plays, because every frame stands alone. Offer it to the user rather than
     * deleting it, or throw it away with [AudioRecorder.cancel]. For a recording that was only
     * prepared and never started there is no audio to keep: the empty file is deleted and the path
     * is `null`.
     *
     * @since 2.2.0
     */
    public data class RecordingLost(
        public val reason: InterruptionReason,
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
 * Why the system refused to start capturing.
 *
 * @since 8.0.0
 */
public enum class StartRefusal { BACKGROUND_RESTRICTED, SESSION_REFUSED, BUSY, UNKNOWN }
