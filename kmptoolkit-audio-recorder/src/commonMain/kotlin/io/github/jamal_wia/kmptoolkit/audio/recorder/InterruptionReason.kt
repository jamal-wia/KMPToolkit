package io.github.jamal_wia.kmptoolkit.audio.recorder

/**
 * Why the system, not the app, ended a recording. Carried by [RecorderState.Interrupted] when the
 * files were finalized.
 *
 * Typed causes, not messages — mapping one onto copy in the right language is the consuming app's
 * job. The set is closed: a `when` over it is exhaustive.
 *
 * @since 2.2.0
 */
public sealed interface InterruptionReason {

    /**
     * The audio session was taken away by the system: a phone call, Siri, an alarm, another app
     * that was given priority: the iOS `AVAudioSession` interruption began, or, on Android API 24 to 28, a phone call
     * rang or was under way (from API 29 the system silences the input instead, [MicrophoneSilenced]). On iOS it is also the
     * reason when the app was suspended while recording without the `audio` background mode
     * (`appWasSuspended`), which iOS reports only once the app returns. In that case the duration
     * is measured up to the moment the interruption was observed, on return, so it can include
     * the time the app was suspended; stop the recording when the app goes to the background if
     * that matters.
     *
     * On a desktop it is the reason, with `wasSuspended`, when the computer slept or hibernated while the input
     * was open: it is noticed once the input delivers again, and with [InterruptionPolicy.CONTINUE] the time
     * asleep is carried as lost audio ([LossCause.INTERRUPTION]).
     *
     * With [InterruptionPolicy.STOP], the default, the recording is over and the files hold the audio up to when
     * the library observed the interruption; [InterruptionPolicy.CONTINUE] carries on when the system allows it.
     *
     * @param wasSuspended whether the system reports that the interruption is the app having been
     *   suspended (iOS) or the computer having slept (desktop), rather than another client taking the session.
     * @since 2.2.0
     */
    public data class AudioSessionInterrupted(public val wasSuspended: Boolean) : InterruptionReason

    /**
     * The hardware muted the built-in microphone, as a closed iPad cover does. iOS only, from iOS 14.5.
     * [InterruptionPolicy.CONTINUE] carries on when the microphone is back.
     *
     * @since 8.0.0
     */
    public data object BuiltInMicrophoneMuted : InterruptionReason

    /**
     * The OS kept the recorder running but silenced its input, so the file keeps growing with
     * silence. Android 10 (API 29) and newer: a phone call, another app with capture priority, or
     * this app capturing from the background without a microphone foreground service. Reported
     * only after the input has stayed silenced for a short debounce, so a brief handover does not
     * end a recording. Not detectable on Android API 24 to 28, where such a recording simply
     * records silence.
     *
     * Ends a recording only with [InterruptionPolicy.STOP]. The files include the silence recorded while the
     * debounce ran.
     *
     * @since 2.2.0
     */
    public data object MicrophoneSilenced : InterruptionReason

    /**
     * The platform's media service or capture stream failed.
     * @param platformCode the platform's own code where it gave one, `null` otherwise. Diagnostic, not a stable
     *   contract.
     * @since 2.2.0
     */
    public data class EngineDied(public val platformCode: Int? = null) : InterruptionReason

    /**
     * The input device disappeared and the request's [DeviceLossPolicy] says to stop.
     *
     * @since 8.0.0
     */
    public data object InputDeviceLost : InterruptionReason

    /**
     * The capture of device audio ended: the Android `MediaProjection` stopped or the iOS broadcast finished.
     *
     * @since 8.0.0
     */
    public data object ProjectionStopped : InterruptionReason
}
