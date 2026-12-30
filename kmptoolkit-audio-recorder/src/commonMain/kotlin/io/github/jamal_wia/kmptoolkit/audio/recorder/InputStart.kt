package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * When a recording may begin if the input it asks for is still coming up, as a Bluetooth headset does for some seconds.
 * The wait happens inside [AudioRecorder.prepare]; [PreparedRecording.input] tells what records in the end. It does not
 * apply to [AudioRecorder.resume]. Only a connected input is waited for, never for somebody to connect one.
 *
 * What it means depends on the selection:
 * - [InputSelection.SystemDefault], [InputSelection.BuiltIn], [InputSelection.BuiltInWithBluetoothOutput]: there is
 *   nothing to wait for.
 * - [InputSelection.PreferWired]: [WaitOrFail] fails when no wired or USB microphone is connected.
 * - [InputSelection.Device]: with [Immediate] or [WaitOrFallBack] a device that is not connected leaves the system's
 *   choice instead of failing `prepare`. A connected one is waited for only on iOS, where it is a Bluetooth one, and on
 *   desktop, where it does not open yet; Android takes it as it is.
 * - [InputSelection.BluetoothHeadset]: without a start, Android waits as for `WaitOrFail(4.seconds)`; iOS and desktop
 *   do not wait, and fail only where no Bluetooth microphone is listed. With [Immediate] or
 *   [WaitOrFallBack] the recording may begin on another microphone and moves to the headset when its link is up, as
 *   [InputSelection.ConnectedHeadset] does for Bluetooth alone.
 * - [InputSelection.ConnectedHeadset]: without a start it is [Immediate]. [WaitOrFallBack] waits for the headset that
 *   wins the priority list; [WaitOrFail] also fails when no listed headset can record.
 *
 * A platform that cannot choose an input at all refuses as it does without a start.
 *
 * @since 8.1.0
 */
public abstract class InputStart internal constructor() {
    /** No waiting: record from what is ready, and move over when the wanted input is ([RecordingEvent.InputChanged]). */
    public object Immediate : InputStart() {
        override fun toString(): String = "InputStart.Immediate"
    }

    /**
     * Wait up to [timeout], then record from what is ready. A Bluetooth headset that comes up later still takes over.
     *
     * @throws IllegalArgumentException when [timeout] is not in 100 ms..30 s.
     */
    public class WaitOrFallBack(public val timeout: Duration = 4.seconds) : InputStart() {
        init {
            requireTimeout(timeout)
        }

        override fun equals(other: Any?): Boolean = this === other || other is WaitOrFallBack && timeout == other.timeout
        override fun hashCode(): Int = timeout.hashCode()
        override fun toString(): String = "InputStart.WaitOrFallBack($timeout)"
    }

    /**
     * Wait up to [timeout], then fail with [RecorderError.InputUnavailable]. Fails at once when no such input is
     * connected.
     *
     * @throws IllegalArgumentException when [timeout] is not in 100 ms..30 s.
     */
    public class WaitOrFail(public val timeout: Duration = 4.seconds) : InputStart() {
        init {
            requireTimeout(timeout)
        }

        override fun equals(other: Any?): Boolean = this === other || other is WaitOrFail && timeout == other.timeout
        override fun hashCode(): Int = 31 * timeout.hashCode() + 1
        override fun toString(): String = "InputStart.WaitOrFail($timeout)"
    }
}

private fun requireTimeout(timeout: Duration) {
    require(timeout >= 100.milliseconds && timeout <= 30.seconds) { "timeout must be in 100ms..30s, was $timeout" }
}

/** How long `prepare` may wait; null where nothing is waited for. */
internal val InputStart?.waitTimeout: Duration?
    get() = when (this) {
        is InputStart.WaitOrFallBack -> timeout
        is InputStart.WaitOrFail -> timeout
        else -> null
    }

/** Whether an input that cannot be had is replaced by another one, as the app asked. */
internal val InputStart?.mayFallBack: Boolean
    get() = this is InputStart.Immediate || this is InputStart.WaitOrFallBack

/**
 * What the platform engines open: a Bluetooth headset that may fall back is a headset followed like any other, with
 * Bluetooth the only listed kind.
 */
internal val RecordingRequest.openedInput: InputSelection?
    get() {
        val selection: InputSelection? = sources.microphoneInput
        if (selection !is InputSelection.BluetoothHeadset || !sources.microphoneStart.mayFallBack) return selection
        return InputSelection.ConnectedHeadset(
            priority = listOf(HeadsetKind.BLUETOOTH),
            preferHighQuality = selection.preferHighQuality,
            callMode = selection.callMode,
        )
    }
