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
    ) : InputSelection() {
        override fun equals(other: Any?): Boolean =
            this === other || other is BluetoothHeadset && preferHighQuality == other.preferHighQuality

        override fun hashCode(): Int = preferHighQuality.hashCode()
        override fun toString(): String = "InputSelection.BluetoothHeadset(preferHighQuality=$preferHighQuality)"
    }

    /** Sound stays in the Bluetooth headset (A2DP) while the phone's own microphone records, where possible. */
    public object BuiltInWithBluetoothOutput : InputSelection() {
        override fun toString(): String = "InputSelection.BuiltInWithBluetoothOutput"
    }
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
