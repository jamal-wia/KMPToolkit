package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.time.Duration

/**
 * Where an [AudioRecorder] is in its lifecycle.
 *
 * @since 8.0.0
 */
public sealed interface RecorderState {

    public data object Idle : RecorderState

    public data object Preparing : RecorderState

    /** Input and outputs are open; no audio is flowing. */
    public data class Ready(public val id: RecordingId) : RecorderState

    /** Audio flows into the pre-roll; nothing is written until start. The platform privacy indicator is on. */
    public data class Armed(public val id: RecordingId) : RecorderState

    public data class Recording(public val id: RecordingId) : RecorderState

    /** Started, waiting for the sound of [StartTrigger.OnSound]. */
    public data class WaitingForSound(public val id: RecordingId) : RecorderState

    /** @param elapsed audio recorded so far. */
    public data class Paused(public val id: RecordingId, public val elapsed: Duration) : RecorderState

    public data class Completed(public val result: RecordingResult) : RecorderState

    /** The system ended the recording; [result] is empty when nothing had been recorded yet. */
    public data class Interrupted(public val result: RecordingResult, public val reason: InterruptionReason) :
        RecorderState

    /** @param partial what was written before the failure, when there is anything. */
    public data class Failed(public val error: RecorderError, public val partial: RecordingResult? = null) :
        RecorderState

    /** Terminal. */
    public data object Released : RecorderState
}

/** Whether audio is being recorded now. */
public val RecorderState.isRecording: Boolean
    get() = this is RecorderState.Recording

/** Whether a started recording is not over yet: recording, waiting for sound or paused. */
public val RecorderState.isActive: Boolean
    get() = this is RecorderState.Recording || this is RecorderState.WaitingForSound || this is RecorderState.Paused
