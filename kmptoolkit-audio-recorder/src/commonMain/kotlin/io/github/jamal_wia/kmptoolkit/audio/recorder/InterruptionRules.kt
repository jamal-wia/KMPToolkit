package io.github.jamal_wia.kmptoolkit.audio.recorder

/**
 * What an interruption does to a recording that is under way. New values may be added: a `when` needs an `else`.
 *
 * @since 8.1.0
 */
public enum class InterruptionAction {
    /** The recording ends as [RecorderState.Interrupted]; its files are finalized and kept. */
    STOP,

    /**
     * The recording moves to [RecorderState.Paused] after a [RecordingEvent.Interrupted] that says why, and stays there
     * until the app calls [AudioRecorder.resume] (or stop, cancel). It never resumes by itself. The time paused is no
     * lost audio. Before `start` there is nothing to pause: it acts as [CONTINUE]. Once asked for, no end of another
     * interruption ends or resumes the recording.
     */
    PAUSE,

    /**
     * The recording goes on by itself as soon as the system allows; what is missing is reported as
     * [RecordingEvent.AudioLost]. If the system says not to resume, or refuses, the recording ends as with [STOP].
     */
    CONTINUE,
}

/**
 * What each kind of interruption does to a recording. When two hit at once the stricter one wins: [InterruptionAction.STOP],
 * then [InterruptionAction.PAUSE], then [InterruptionAction.CONTINUE]. A failed engine and an ended device-audio capture
 * always end the recording.
 *
 * @param audioTaken the system or another app took the microphone: an assistant, an alarm, another app, a call the
 *   platform does not name as one, the app suspended, the computer asleep, the built-in microphone muted.
 * @param phoneCall a phone call, where the platform names it: Android only, and only calls of the phone itself, not of a
 *   VoIP app. Everywhere else, iOS included, a call follows [audioTaken]. The same as [audioTaken] by default.
 * @param inputLost the device that was recording is gone: unplugged, switched off, out of range. With
 *   [InterruptionAction.CONTINUE], the default, the recording goes on with another input, told by
 *   [RecordingEvent.InputChanged]. Applies to every [InputSelection], a followed headset included. A headset that is
 *   replaced by a preferred one while still connected is not lost.
 * @since 8.1.0
 */
public class InterruptionRules(
    public val audioTaken: InterruptionAction = InterruptionAction.STOP,
    public val phoneCall: InterruptionAction = audioTaken,
    public val inputLost: InterruptionAction = InterruptionAction.CONTINUE,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is InterruptionRules && audioTaken == other.audioTaken &&
            phoneCall == other.phoneCall && inputLost == other.inputLost

    override fun hashCode(): Int = 31 * (31 * audioTaken.hashCode() + phoneCall.hashCode()) + inputLost.hashCode()

    override fun toString(): String =
        "InterruptionRules(audioTaken=$audioTaken, phoneCall=$phoneCall, inputLost=$inputLost)"

    /** The rule of a taken input, which [inCall] says to be a phone call's. */
    internal fun ruleFor(inCall: Boolean): InterruptionAction = if (inCall) phoneCall else audioTaken
}
