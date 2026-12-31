@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.testing

import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputStart
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetSwitching
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceId
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderOperation
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineCallResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineSink
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.PermissionState
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One step of a [ScriptedAudioInput].
 *
 * @since 8.0.0
 */
public sealed interface ScriptStep {
    /** Delivers [samples], interleaved in the requested channel count. */
    public class Audio(public val samples: FloatArray, public val track: Int = 0) : ScriptStep

    /** The platform loses [frames] before the next audio of [track]. */
    public class Gap(public val frames: Long, public val track: Int = 0) : ScriptStep

    /** A phone call, another app or the system takes the input for [reason]. */
    public class Interruption(public val reason: InterruptionReason) : ScriptStep

    /** The interruption is over; with [shouldResume] the platform expects the recording to go on. */
    public class InterruptionEnded(public val shouldResume: Boolean = true) : ScriptStep

    /** Another microphone is used from now on. */
    public class InputChanged(public val input: ActualInput) : ScriptStep

    /** The system silences the input, or stops doing so. */
    public class Silenced(public val silenced: Boolean) : ScriptStep

    /** The chosen device is gone. */
    public data object DeviceLost : ScriptStep

    /** A headset of [kind] is connected; see [ScriptedAudioInput.connectHeadset]. */
    public class HeadsetConnected(public val kind: HeadsetKind) : ScriptStep

    /** The headset of [kind] is gone; see [ScriptedAudioInput.disconnectHeadset]. */
    public class HeadsetDisconnected(public val kind: HeadsetKind) : ScriptStep

    /** Any engine report the steps above do not name; needs the internal engine API. */
    public class Event(public val event: EngineEvent, public val track: Int = 0) : ScriptStep

    /** Delivery stops here until [ScriptedAudioInput.play] is called again. */
    public data object Hold : ScriptStep
}

/**
 * A microphone that says what the test wrote down. Nothing is delivered on its own: the test calls [play], which
 * hands the steps to the recorder on the calling thread up to the next [ScriptStep.Hold].
 *
 * The script starts over with every [open]. A stopped input does not start again until it is opened anew, as a
 * platform input.
 *
 * @param timeSource capture timestamps are the time passed on it since [open]; `null`, the default, gives blocks no
 *   timestamp, so that nothing in a test depends on the wall clock.
 * @since 8.0.0
 */
public class ScriptedAudioInput(
    private val script: List<ScriptStep>,
    private val timeSource: TimeSource.WithComparableMarks? = null,
) : AudioInputEngine {
    private val mutableDevices: MutableStateFlow<List<AudioDeviceInfo>> = MutableStateFlow(emptyList())
    override val devices: StateFlow<List<AudioDeviceInfo>> = mutableDevices.asStateFlow()

    /** What [permission] answers. */
    public var permissionState: PermissionState = PermissionState.GRANTED

    /** When set, [open] refuses with it. */
    public var openFailure: RecorderError? = null

    /**
     * When set, [support] answers with it instead of "everything is supported", where every
     * [io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal] is supported too. The recorder refuses an explicit
     * signal that this report marks [Support.No] with
     * [io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError.UnsupportedCaptureOption].
     */
    public var supportAnswer: ((RecordingRequest) -> SupportReport)? = null

    /**
     * The input [open] reports, with the signal that really opens
     * ([io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput.signal]); null, the default, reports none.
     */
    public var actualInput: ActualInput? = null

    /** The headsets connected now, for a recording of [InputSelection.ConnectedHeadset]. */
    public var connectedHeadsets: Set<HeadsetKind> = emptySet()
        private set

    /**
     * How long the link of a connected Bluetooth headset takes to come up at [open], in the time of the test's
     * dispatcher; [Duration.INFINITE] is a link that never comes up. Zero, the default, has it up at once. A recording
     * that waits for its input ([io.github.jamal_wia.kmptoolkit.audio.recorder.InputStart]) waits this out; otherwise,
     * or when the wait is over first, it records from what is ready until [connectHeadset] brings the link up.
     *
     * With a delay or an [io.github.jamal_wia.kmptoolkit.audio.recorder.InputStart], a
     * [InputSelection.BluetoothHeadset] or a `WaitOrFail` of [InputSelection.PreferWired] fails at once where no such
     * headset is connected; [InputSelection.Device] is not modelled.
     *
     * @since 8.1.0
     */
    public var bluetoothLinkDelay: Duration = Duration.ZERO

    /** A Bluetooth headset that is connected and whose link is not up. */
    private var linkDown: Boolean = false

    /** The priority of the open recording when it follows headsets. */
    private var priority: List<HeadsetKind>? = null
    private var stays: Boolean = false
    private var recordingRate: Int? = null

    /** The kind last reported as the input; `null` is the built-in microphone. */
    private var chosen: HeadsetKind? = null

    /**
     * Connects a headset of [kind], at any time: before the recorder is prepared, while it records or while it is
     * paused. A recording of [InputSelection.ConnectedHeadset] then follows its priority and is told of the input that
     * records, when that changes; a recording of another selection is told nothing. A Bluetooth link is up at once:
     * script a refused one by not connecting it.
     */
    public fun connectHeadset(kind: HeadsetKind) {
        if (kind == HeadsetKind.BLUETOOTH) linkDown = false
        connectedHeadsets = connectedHeadsets + kind
        follow()
    }

    /**
     * Removes the headset of [kind]; see [connectHeadset]. Where it was the one recording, a lost device is reported,
     * which the request's [io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionRules.inputLost] decides about.
     */
    public fun disconnectHeadset(kind: HeadsetKind) {
        connectedHeadsets = connectedHeadsets - kind
        if (priority != null && chosen == kind) sink?.onEvent(generation, 0, EngineEvent.DeviceLost)
        follow()
    }

    private fun winner(order: List<HeadsetKind>): HeadsetKind? =
        order.firstOrNull { it in connectedHeadsets && !(it == HeadsetKind.BLUETOOTH && linkDown) }

    private fun follow() {
        val order: List<HeadsetKind> = priority ?: return
        val held: HeadsetKind? = chosen?.takeIf { stays && it in connectedHeadsets }
        val now: HeadsetKind? = held ?: winner(order)
        if (now == chosen) return
        chosen = now
        sink?.onEvent(generation, 0, EngineEvent.InputChanged(inputOf(now)))
    }

    private fun inputOf(headset: HeadsetKind?): ActualInput {
        val kind: InputKind = when (headset) {
            null -> InputKind.BUILT_IN
            HeadsetKind.WIRED -> InputKind.WIRED_HEADSET
            HeadsetKind.USB -> InputKind.USB
            HeadsetKind.BLUETOOTH -> InputKind.BLUETOOTH_SCO
        }
        val device = AudioDeviceInfo(
            id = AudioDeviceId("scripted-${kind.name.lowercase()}"),
            kind = kind,
            name = null,
            isInput = true,
            isOutput = false,
            sampleRates = emptyList(),
            maxChannelCount = null,
        )
        return ActualInput(device, kind, recordingRate, actualInput?.signal ?: ActualSignal.UNKNOWN)
    }

    /** How often each call was made. */
    public var openCount: Int = 0
        private set
    public var startCount: Int = 0
        private set
    public var stopCount: Int = 0
        private set
    public var closeCount: Int = 0
        private set

    private var sink: EngineSink? = null
    private var generation: Long = 0
    private var channelCount: Int = 1
    private var next: Int = 0
    private var running: Boolean = false
    private var stopped: Boolean = false
    private var openedAt: kotlin.time.ComparableTimeMark? = null
    private val gaps: MutableMap<Int, Long> = mutableMapOf()

    override fun permission(): PermissionState = permissionState

    override suspend fun support(request: RecordingRequest): SupportReport =
        supportAnswer?.invoke(request) ?: everything()

    private fun everything(): SupportReport = everythingSupported()

    override suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult {
        openCount++
        openFailure?.let { return EngineOpenResult.Refused(it) }
        this.sink = sink
        generation = spec.generation
        channelCount = spec.request.format.channelCount
        next = 0
        gaps.clear()
        openedAt = timeSource?.markNow()
        stopped = false
        val start: InputStart? = spec.request.sources.microphoneStart
        val selection: InputSelection? = spec.request.sources.microphoneInput
        val fallsBack: Boolean = start is InputStart.Immediate || start is InputStart.WaitOrFallBack
        // A Bluetooth headset that may fall back is followed like any other.
        val followed: InputSelection.ConnectedHeadset? = selection as? InputSelection.ConnectedHeadset
            ?: (selection as? InputSelection.BluetoothHeadset)?.takeIf { fallsBack }
                ?.let { InputSelection.ConnectedHeadset(priority = listOf(HeadsetKind.BLUETOOTH)) }
        priority = followed?.priority
        stays = followed?.switching == HeadsetSwitching.STAY_WITH_CURRENT
        recordingRate = spec.request.format.sampleRate
        linkDown = bluetoothLinkDelay > Duration.ZERO
        val wired: Boolean = HeadsetKind.WIRED in connectedHeadsets || HeadsetKind.USB in connectedHeadsets
        val refusal: RecorderError? = if (selection == InputSelection.PreferWired && start is InputStart.WaitOrFail) {
            absent().takeUnless { wired }
        } else if (selection is InputSelection.BluetoothHeadset && followed == null) {
            refusalOfLink(start)
        } else {
            refusalOfStart(start, followed)
        }
        refusal?.let { return EngineOpenResult.Refused(it) }
        chosen = priority?.let { winner(it) }
        return EngineOpenResult.Opened(
            format = ActualFormat(spec.request.format, null, null, CapturePrecision.FLOAT32, null),
            input = if (priority == null) actualInput else inputOf(chosen),
            processing = AppliedProcessing(Applied.OFF, Applied.OFF, Applied.OFF, Applied.OFF, null),
        )
    }

    /** Waits for the link as [start] says; the refusal of a start that must not do without its headset. */
    private suspend fun refusalOfStart(
        start: InputStart?,
        followed: InputSelection.ConnectedHeadset?,
    ): RecorderError? {
        val timeout: Duration? = when (start) {
            is InputStart.WaitOrFallBack -> start.timeout
            is InputStart.WaitOrFail -> start.timeout
            else -> null
        }
        if (timeout == null) return null
        if (followed == null) return null
        // Waited for only where the Bluetooth headset is the one that wins the list.
        val wins: Boolean =
            followed.priority.firstOrNull { it in connectedHeadsets } == HeadsetKind.BLUETOOTH
        if (wins && linkDown) {
            delay(minOf(bluetoothLinkDelay, timeout))
            linkDown = bluetoothLinkDelay > timeout
        }
        if (start !is InputStart.WaitOrFail || winner(followed.priority) != null) return null
        return absent()
    }

    private fun absent(): RecorderError =
        RecorderError.InputUnavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT))

    /** A Bluetooth headset that must record is waited for, for four seconds where no start says how long. */
    private suspend fun refusalOfLink(start: InputStart?): RecorderError? {
        // As on the platforms, a headset nobody connected is not waited for. A script of 8.0.0, with neither a start
        // nor a link delay, needs no headset.
        val scripted: Boolean = start != null || bluetoothLinkDelay > Duration.ZERO
        if (scripted && HeadsetKind.BLUETOOTH !in connectedHeadsets) return absent()
        if (!linkDown) return null
        val timeout: Duration = (start as? InputStart.WaitOrFail)?.timeout ?: 4.seconds
        delay(minOf(bluetoothLinkDelay, timeout))
        linkDown = bluetoothLinkDelay > timeout
        if (!linkDown) return null
        return absent()
    }

    override fun start(): EngineCallResult {
        startCount++
        if (stopped) {
            return EngineCallResult.Failure(
                RecorderError.EngineFailure(RecorderOperation.START, IllegalStateException("start after stop")),
            )
        }
        running = true
        return EngineCallResult.Success
    }

    override fun pause(): EngineCallResult {
        running = false
        return EngineCallResult.Success
    }

    override fun resume(): EngineCallResult {
        running = true
        return EngineCallResult.Success
    }

    override fun stop() {
        stopCount++
        running = false
        stopped = true
    }

    override fun close() {
        closeCount++
        running = false
        sink = null
        priority = null
    }

    /**
     * Delivers the following steps up to and including the next [ScriptStep.Hold], or to the end.
     *
     * @return how many steps were consumed; 0 when the input is not started or the script is over.
     */
    public fun play(): Int {
        var consumed = 0
        while (running && next < script.size) {
            val target: EngineSink = sink ?: break
            val step: ScriptStep = script[next++]
            consumed++
            when (step) {
                is ScriptStep.Audio -> target.onAudio(
                    generation,
                    step.track,
                    step.samples,
                    0,
                    step.samples.size / channelCount,
                    channelCount,
                    CapturePrecision.FLOAT32,
                    openedAt?.elapsedNow()?.inWholeNanoseconds,
                    gaps.remove(step.track) ?: 0L,
                )

                is ScriptStep.Gap -> gaps[step.track] = (gaps[step.track] ?: 0L) + step.frames
                is ScriptStep.Event -> target.onEvent(generation, step.track, step.event)
                is ScriptStep.Interruption ->
                    target.onEvent(generation, 0, EngineEvent.Interrupted(step.reason))
                is ScriptStep.InterruptionEnded ->
                    target.onEvent(generation, 0, EngineEvent.InterruptionEnded(step.shouldResume))
                is ScriptStep.InputChanged -> target.onEvent(generation, 0, EngineEvent.InputChanged(step.input))
                is ScriptStep.Silenced -> target.onEvent(generation, 0, EngineEvent.Silenced(step.silenced))
                ScriptStep.DeviceLost -> target.onEvent(generation, 0, EngineEvent.DeviceLost)
                is ScriptStep.HeadsetConnected -> connectHeadset(step.kind)
                is ScriptStep.HeadsetDisconnected -> disconnectHeadset(step.kind)
                ScriptStep.Hold -> return consumed
            }
        }
        return consumed
    }
}
