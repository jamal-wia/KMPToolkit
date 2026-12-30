package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.jvm.JvmInline

/**
 * Which microphone records. New values may be added.
 *
 * @since 8.0.0
 */
public abstract class InputSelection internal constructor() {
    /** The system's own routing; nothing is pinned. */
    public object SystemDefault : InputSelection() {
        override fun toString(): String = "InputSelection.SystemDefault"
    }

    /** The built-in microphone even when a headset is connected. */
    public object BuiltIn : InputSelection() {
        override fun toString(): String = "InputSelection.BuiltIn"
    }

    /** A wired or USB microphone while one is connected, otherwise the system's choice. */
    public object PreferWired : InputSelection() {
        override fun toString(): String = "InputSelection.PreferWired"
    }

    /** One device from [AudioInputs.devices]; if it disappears, the [DeviceLossPolicy] applies. */
    public class Device(public val id: AudioDeviceId) : InputSelection() {
        override fun equals(other: Any?): Boolean = this === other || other is Device && id == other.id
        override fun hashCode(): Int = id.hashCode()
        override fun toString(): String = "InputSelection.Device($id)"
    }

    /**
     * The Bluetooth headset microphone. This has a global effect: Android opens the call link for the whole app and
     * moves output to it; iOS enables the hands-free profile, which moves the app's output to the call link (or uses
     * full-band recording on iOS 26 when [preferHighQuality] and supported).
     */
    public class BluetoothHeadset(
        /** Ask for the high quality Bluetooth recording mode. Only iOS has one: Android and desktop ignore it. */
        public val preferHighQuality: Boolean = true,
        /** Whether taking the headset puts the phone in call mode, see [BluetoothCallMode]. */
        public val callMode: BluetoothCallMode = BluetoothCallMode.HOLD,
    ) : InputSelection() {
        override fun equals(other: Any?): Boolean =
            this === other || other is BluetoothHeadset && preferHighQuality == other.preferHighQuality &&
                callMode == other.callMode

        override fun hashCode(): Int = 31 * preferHighQuality.hashCode() + callMode.hashCode()
        override fun toString(): String =
            "InputSelection.BluetoothHeadset(preferHighQuality=$preferHighQuality, callMode=$callMode)"
    }

    /**
     * Whichever headset is connected, followed for the whole recording, else the built-in microphone. Headsets may
     * arrive and leave at any time, also before `prepare`, before `start` and during a pause; the recording goes on in
     * the same files and streams with the same format, and [RecordingEvent.InputChanged] tells what records now. Audio
     * lost at a switch is reported as gaps are reported otherwise.
     *
     * [priority] says which kinds of headset are taken and which wins when several are connected: the first connected
     * kind of the list records, a kind that is not listed is never picked (a list without
     * [HeadsetKind.BLUETOOTH] never touches Bluetooth), and the built-in microphone is always the last resort, not
     * listed. A headset of a higher kind that arrives takes over; one of a lower kind does not. By default a wired
     * headset comes first, then a USB one, then a Bluetooth one. With
     * [HeadsetSwitching.STAY_WITH_CURRENT] no arrival takes over from a headset that records: see [switching].
     *
     * Having no headset is never an error. [DeviceLossPolicy] does not apply to this selection; losing the headset
     * that records is subject to [InterruptionRules.inputLost] where the request names rules, and by default the
     * recording goes on. A Bluetooth headset that cannot be brought up (refused, timed out, gone meanwhile) does not fail
     * the recording either: it goes on from the microphone it records from, and the actual input says so. By
     * default the recording does not wait for a Bluetooth link: it starts from the current microphone and moves over
     * when the link is up. [InputStart] asks for a wait, or for a failure without a headset.
     *
     * A Bluetooth headset that becomes the input has the global effect of [BluetoothHeadset], and it is undone when
     * the headset leaves or one of a higher kind takes over: playback moves to the call link, at call quality.
     *
     * Platforms: Android; iOS, where the session allows hands-free headsets from the start when the list has
     * [HeadsetKind.BLUETOOTH], so that one connected later is offered, and it is refused when the app manages the audio
     * session itself; desktop only where [BluetoothHeadset] and [PreferWired] can be told apart (a native host),
     * otherwise the support query says the platform cannot. What counts as [HeadsetKind.WIRED] or [HeadsetKind.USB]
     * is the system's word: some report a USB or adapter headset as the other one, and list both kinds to take either.
     *
     * @throws IllegalArgumentException when [priority] is empty or names a kind twice.
     * @since 8.0.0
     */
    public class ConnectedHeadset(
        priority: List<HeadsetKind> = listOf(HeadsetKind.WIRED, HeadsetKind.USB, HeadsetKind.BLUETOOTH),
        /** Ask for the high quality Bluetooth recording mode. Only iOS has one: Android and desktop ignore it. */
        public val preferHighQuality: Boolean = true,
        /** Whether a better headset that arrives takes over from the one that records. */
        public val switching: HeadsetSwitching = HeadsetSwitching.TO_PREFERRED,
        /** Whether taking a Bluetooth headset puts the phone in call mode, see [BluetoothCallMode]. */
        public val callMode: BluetoothCallMode = BluetoothCallMode.HOLD,
    ) : InputSelection() {
        /** The kinds of headset that are taken, the preferred one first. */
        public val priority: List<HeadsetKind> = priority.toList()

        init {
            require(this.priority.isNotEmpty()) { "priority must name at least one kind" }
            require(this.priority.distinct().size == this.priority.size) {
                "priority must not name a kind twice, was ${this.priority}"
            }
        }

        override fun equals(other: Any?): Boolean =
            this === other ||
                other is ConnectedHeadset && priority == other.priority &&
                    preferHighQuality == other.preferHighQuality && switching == other.switching &&
                    callMode == other.callMode

        override fun hashCode(): Int = 31 * (31 * (31 * priority.hashCode() + preferHighQuality.hashCode()) +
            switching.hashCode()) + callMode.hashCode()

        override fun toString(): String = "InputSelection.ConnectedHeadset(priority=$priority, " +
            "preferHighQuality=$preferHighQuality, switching=$switching, callMode=$callMode)"
    }

    /** Sound stays in the Bluetooth headset (A2DP) while the phone's own microphone records, where possible. */
    public object BuiltInWithBluetoothOutput : InputSelection() {
        override fun toString(): String = "InputSelection.BuiltInWithBluetoothOutput"
    }
}

/**
 * A kind of headset or external microphone, for the priority of [InputSelection.ConnectedHeadset].
 *
 * @since 8.0.0
 */
public enum class HeadsetKind {
    /** A headset or microphone on the headphone jack. */
    WIRED,

    /** A USB headset or microphone. */
    USB,

    /** A Bluetooth headset, classic or LE. */
    BLUETOOTH,
}

/**
 * When [InputSelection.ConnectedHeadset] moves from the headset that records to another one. It covers every pair of
 * headsets, also a Bluetooth LE headset arriving while a classic one records. In both modes a headset that leaves, or
 * whose link is given up, is replaced by the next one of the priority list, and a headset that arrives while the
 * built-in microphone records takes over.
 *
 * @since 8.0.0
 */
public enum class HeadsetSwitching {
    /** A headset of a higher kind that arrives takes over (and LE takes over from classic Bluetooth). */
    TO_PREFERRED,

    /**
     * The headset that records stays for as long as it is connected, whatever arrives. A microphone that only stands
     * in while a Bluetooth link comes up is not held on to: the headset that was being brought up still takes over.
     */
    STAY_WITH_CURRENT,
}

/**
 * Whether taking a Bluetooth headset microphone on Android sets `MODE_IN_COMMUNICATION`. Android only: iOS and desktop
 * have no such mode and ignore it.
 *
 * @since 8.0.0
 */
public enum class BluetoothCallMode {
    /**
     * The mode is taken with the headset, which is the documented way to reach its microphone. It affects the whole
     * phone while held: other apps' sound moves to the call link or drops, the volume keys change the call volume.
     */
    HOLD,

    /**
     * The headset is asked for without the call mode. Whether the link comes up then depends on the Android version and
     * the device maker, an app that holds the call mode wins over the request, and the platform may apply the request
     * only while the app records or plays. Where the link does not come up, the headset is treated as any that fails: a
     * [InputSelection.BluetoothHeadset] fails `prepare` with [RecorderError.InputUnavailable], a followed one is given
     * up (and asked for again) while another microphone records. A classic headset counts as up only once its call
     * link is; an LE headset has no such signal, so for it being named as the communication device is all the library
     * can tell. Echo cancellation and noise suppression still take the call mode themselves.
     */
    AVOID,
}

/**
 * Identifier of an audio device, as the platform reports it.
 *
 * @since 8.0.0
 */
@JvmInline
public value class AudioDeviceId(public val value: String)

/**
 * The input that is actually recording.
 *
 * @param device the device, or null when the platform does not tell.
 * @param kind what kind of input it is.
 * @param sampleRate rate of the input link, an indicator of bandwidth (8000 or 16000 on a narrow-band link), or
 *   null when unknown.
 * @param signal the signal of the microphone that really records, which differs from what the app asked
 *   ([RecordingRequest.inputSignal]) only for [InputSignal.AUTO]; [ActualSignal.UNKNOWN] when the platform does not
 *   tell or the input is no microphone.
 * @since 8.0.0
 */
public class ActualInput(
    public val device: AudioDeviceInfo?,
    public val kind: InputKind,
    public val sampleRate: Int?,
    public val signal: ActualSignal = ActualSignal.UNKNOWN,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is ActualInput && device == other.device && kind == other.kind &&
            sampleRate == other.sampleRate && signal == other.signal

    override fun hashCode(): Int =
        31 * (31 * (31 * (device?.hashCode() ?: 0) + kind.hashCode()) + (sampleRate ?: 0)) + signal.hashCode()

    override fun toString(): String = "ActualInput(device=$device, kind=$kind, sampleRate=$sampleRate, signal=$signal)"

    /** A copy that reports [signal]. */
    internal fun withSignal(signal: ActualSignal): ActualInput = ActualInput(device, kind, sampleRate, signal)
}

/**
 * One audio device of the system.
 *
 * @param name the platform's product name of the device, or null when it has none. It is data from the system, not
 *   text made by this library.
 * @since 8.0.0
 */
public class AudioDeviceInfo(
    public val id: AudioDeviceId,
    public val kind: InputKind,
    public val name: String?,
    public val isInput: Boolean,
    public val isOutput: Boolean,
    public val sampleRates: List<Int>,
    public val maxChannelCount: Int?,
) {
    private fun fields(): List<Any?> = listOf(id, kind, name, isInput, isOutput, sampleRates, maxChannelCount)

    override fun equals(other: Any?): Boolean =
        this === other || other is AudioDeviceInfo && fields() == other.fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String =
        "AudioDeviceInfo(id=$id, kind=$kind, name=$name, isInput=$isInput, isOutput=$isOutput, " +
            "sampleRates=$sampleRates, maxChannelCount=$maxChannelCount)"
}

/**
 * Kind of an input.
 *
 * @since 8.0.0
 */
public enum class InputKind {
    BUILT_IN,
    WIRED_HEADSET,
    USB,
    BLUETOOTH_SCO,
    BLUETOOTH_LE,
    BLUETOOTH_HIGH_QUALITY,
    LINE_IN,
    DEVICE_AUDIO,
    BROADCAST,
    OTHER,
}
