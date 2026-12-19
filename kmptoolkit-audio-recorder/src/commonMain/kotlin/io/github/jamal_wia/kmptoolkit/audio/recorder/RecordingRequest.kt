package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * A recording's identity: a string the app may supply, for example its own session id.
 *
 * @throws IllegalArgumentException when [value] is blank or longer than 128 characters.
 * @since 8.0.0
 */
@JvmInline
public value class RecordingId(public val value: String) {
    init {
        require(value.isNotBlank() && value.length <= MAX_LENGTH) {
            "RecordingId must be non-blank and at most $MAX_LENGTH characters"
        }
    }

    public companion object {
        private const val MAX_LENGTH: Int = 128

        /** A new identity, unique without coordination between processes. */
        @OptIn(ExperimentalUuidApi::class)
        public fun random(): RecordingId = RecordingId(Uuid.random().toHexString())
    }
}

/**
 * Everything one recording needs.
 *
 * @param outputs where the audio goes; there is no default file.
 * @param sources what is recorded.
 * @param format the format every output receives.
 * @param processing platform processing, off by default.
 * @param id identity of the recording.
 * @param interruption what a system interruption does.
 * @param deviceLoss what the loss of the input device does.
 * @param pause what a pause does to the input.
 * @param preRoll audio kept from before start, 0..60 s.
 * @param trigger when recording begins after start.
 * @param split splitting of file outputs into parts, or null for none.
 * @param monitoring hearing yourself while recording, or null for none.
 * @param level level metering settings.
 * @param storage directory and name prefix of generated files.
 * @param minimumFreeSpaceBytes free space checked at prepare and kept as a reserve while recording; 0 turns it off.
 * @param playback what playback and other apps' audio do while the microphone is held; null is `PlaybackPolicy()`,
 *   which pauses other apps' audio where the platform can (see [PlaybackPolicy]).
 * @param privacySensitive asks the system not to hand the microphone to another app that would record beside this one
 *   (Android 11, API 30, `AudioRecord.Builder.setPrivacySensitive`). `false` leaves it to the platform, which may treat
 *   a recording with voice processing as sensitive on its own. Refused with [RecorderError.UnsupportedCaptureOption]
 *   where it cannot be asked; [SupportReport.privacySensitive] answers in advance.
 * @param inputSignal which signal of the microphone records: [InputSignal.AUTO] lets the library pick (the default),
 *   [InputSignal.RAW], [InputSignal.SPEECH] and [InputSignal.STANDARD] choose it exactly. An explicit choice that cannot be honoured is refused
 *   with [RecorderError.UnsupportedCaptureOption] ([CaptureOption.INPUT_SIGNAL]), never replaced by another signal, and
 *   an explicit choice together with a [ProcessingRequest] feature asked with [Toggle.ON] is refused with
 *   [RecorderError.UnsupportedProcessing] (those features need another signal or an effect on top). The signal that
 *   really opens is [ActualInput.signal]; [SupportReport.inputSignals] answers in advance.
 * @param silencedGrace how long the system must keep the input silenced, while recording, before that ends the
 *   recording under [InterruptionPolicy.STOP]; a shorter silencing (an assistant listening, another app taking the
 *   microphone for a moment) is only reported as [RecordingEvent.InputSilenced]. 400 ms by default. It matters where
 *   the system silences an input at all (Android 10, API 29, and newer); iOS tells an interruption instead, which ends
 *   the recording at once, and desktop silence never ends one. Not used under [InterruptionPolicy.CONTINUE].
 *   [Duration.INFINITE] means a silencing never ends the recording.
 * @param preferNoSystemAlertInterruptions iOS 14.5 and newer: asks that ringtones and system alerts do not interrupt
 *   the recording (`AVAudioSession.setPrefersNoInterruptionsFromSystemAlerts`). Where incoming calls are shown as a
 *   banner, the ringtone is then silent and the recording goes on unless the call is answered; where they take the
 *   full screen, it has no effect. It holds only while recording (not while paused or prepared), and the value found
 *   before is put back afterwards. It is the microphone recording's: a recording of device audio alone ignores it.
 *   With an app-owned audio session (`managesAudioSession = false`) `prepare` refuses it with
 *   [RecorderError.UnsupportedCaptureOption] ([CaptureOption.NO_SYSTEM_ALERT_INTERRUPTIONS]). Android, desktop and
 *   older iOS ignore it.
 * @throws IllegalArgumentException when [preRoll], [minimumFreeSpaceBytes] or [silencedGrace] is out of range.
 * @since 8.0.0
 */
public class RecordingRequest(
    public val outputs: RecordingOutputs,
    public val sources: AudioSources = AudioSources.microphone(),
    public val format: CaptureFormat = CaptureFormat(),
    public val processing: ProcessingRequest = ProcessingRequest.Off,
    public val id: RecordingId = RecordingId.random(),
    public val interruption: InterruptionPolicy = InterruptionPolicy.STOP,
    public val deviceLoss: DeviceLossPolicy = DeviceLossPolicy.FOLLOW_SYSTEM,
    public val pause: PauseBehavior = PauseBehavior.RELEASE_INPUT,
    public val preRoll: Duration = Duration.ZERO,
    public val trigger: StartTrigger = StartTrigger.Immediate,
    public val split: SplitPolicy? = null,
    public val monitoring: Monitoring? = null,
    public val level: LevelSettings = LevelSettings(),
    public val storage: RecordingStorage = RecordingStorage(),
    public val minimumFreeSpaceBytes: Long = 8L * 1024 * 1024,
    public val playback: PlaybackPolicy? = null,
    public val privacySensitive: Boolean = false,
    public val inputSignal: InputSignal = InputSignal.AUTO,
    public val silencedGrace: Duration = 400.milliseconds,
    public val preferNoSystemAlertInterruptions: Boolean = false,
) {
    init {
        require(preRoll >= Duration.ZERO && preRoll <= 60.seconds) { "preRoll must be in 0..60s, was $preRoll" }
        require(minimumFreeSpaceBytes >= 0) {
            "minimumFreeSpaceBytes must not be negative, was $minimumFreeSpaceBytes"
        }
        require(silencedGrace >= Duration.ZERO) { "silencedGrace must not be negative, was $silencedGrace" }
    }

    /** A copy with [processing]; every constructor parameter has to be passed on here. */
    internal fun withProcessing(processing: ProcessingRequest): RecordingRequest = RecordingRequest(
        outputs = outputs,
        sources = sources,
        format = format,
        processing = processing,
        id = id,
        interruption = interruption,
        deviceLoss = deviceLoss,
        pause = pause,
        preRoll = preRoll,
        trigger = trigger,
        split = split,
        monitoring = monitoring,
        level = level,
        storage = storage,
        minimumFreeSpaceBytes = minimumFreeSpaceBytes,
        playback = playback,
        privacySensitive = privacySensitive,
        inputSignal = inputSignal,
        silencedGrace = silencedGrace,
        preferNoSystemAlertInterruptions = preferNoSystemAlertInterruptions,
    )

    /** A copy with another [playback]. */
    internal fun withPlayback(playback: PlaybackPolicy?): RecordingRequest = RecordingRequest(
        outputs = outputs,
        sources = sources,
        format = format,
        processing = processing,
        id = id,
        interruption = interruption,
        deviceLoss = deviceLoss,
        pause = pause,
        preRoll = preRoll,
        trigger = trigger,
        split = split,
        monitoring = monitoring,
        level = level,
        storage = storage,
        minimumFreeSpaceBytes = minimumFreeSpaceBytes,
        playback = playback,
        privacySensitive = privacySensitive,
        inputSignal = inputSignal,
        silencedGrace = silencedGrace,
        preferNoSystemAlertInterruptions = preferNoSystemAlertInterruptions,
    )

    private fun fields(): List<Any?> = listOf(
        outputs, sources, format, processing, id, interruption, deviceLoss, pause, preRoll, trigger, split,
        monitoring, level, storage, minimumFreeSpaceBytes, playback, privacySensitive, inputSignal, silencedGrace,
        preferNoSystemAlertInterruptions,
    )

    override fun equals(other: Any?): Boolean =
        this === other || other is RecordingRequest && fields() == other.fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String =
        "RecordingRequest(outputs=$outputs, sources=$sources, format=$format, processing=$processing, id=$id, " +
            "interruption=$interruption, deviceLoss=$deviceLoss, pause=$pause, preRoll=$preRoll, " +
            "trigger=$trigger, split=$split, monitoring=$monitoring, level=$level, storage=$storage, " +
            "minimumFreeSpaceBytes=$minimumFreeSpaceBytes, playback=$playback, privacySensitive=$privacySensitive, " +
            "inputSignal=$inputSignal, silencedGrace=$silencedGrace, " +
            "preferNoSystemAlertInterruptions=$preferNoSystemAlertInterruptions)"
}

/** What the platform engines follow: the app's wish, or the default where it expressed none. */
internal val RecordingRequest.playbackOrDefault: PlaybackPolicy get() = playback ?: PlaybackPolicy()
