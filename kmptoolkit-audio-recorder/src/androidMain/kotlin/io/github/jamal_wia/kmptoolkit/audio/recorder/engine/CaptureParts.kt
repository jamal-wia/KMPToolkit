@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputStart
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/* The three policies the capture engine delegates to: processing, microphone routing and device audio. */

/** Platform processing of the microphone. */
internal interface CaptureProcessing {
    /** Why [request] next to the explicit [signal] cannot be met at all, or null. */
    fun refusal(request: ProcessingRequest, signal: InputSignal = InputSignal.AUTO): RecorderError?

    /** Whether [feature] can be given next to [signal]. */
    fun support(feature: ProcessingFeature, signal: InputSignal = InputSignal.AUTO): Support

    /** Whether [signal] can be opened on this device, before trying. */
    fun signalSupport(signal: InputSignal): Support

    /** The `MediaRecorder.AudioSource` the microphone record is built with. */
    fun source(request: ProcessingRequest, signal: InputSignal = InputSignal.AUTO): Int

    /**
     * Creates and configures the effects of the record session [sessionId] and reads back what is applied to audio of
     * [source], the `MediaRecorder.AudioSource` the record was built with.
     */
    fun attach(sessionId: Int, request: ProcessingRequest, source: Int): AttachedProcessing
}

internal interface AttachedProcessing {
    val applied: AppliedProcessing

    fun release()
}

/** Thrown by a [CaptureRouting] or [DeviceTrackSource] that cannot open. */
internal class CaptureRefusedException(val error: RecorderError) : RuntimeException(error.toString())

/** Which microphone records. */
internal interface CaptureRouting {
    fun support(selection: InputSelection, start: InputStart? = null): Support

    /**
     * Sets up what [selection] needs, waiting as [start] says; throws [CaptureRefusedException] and leaves nothing set
     * when it cannot. A lost input is reported only where [onLoss] is not [InterruptionAction.CONTINUE], and one of the
     * system's own choice only with [reportsEveryLoss].
     */
    suspend fun open(
        selection: InputSelection,
        onLoss: InterruptionAction,
        wish: RouteWish? = null,
        start: InputStart? = null,
        reportsEveryLoss: Boolean = false,
    ): MicrophoneRoute
}

internal interface MicrophoneRoute {
    /**
     * Pins a freshly built record and reports input changes and device loss through [emit] until [unbind]. Called
     * again for every record after a release.
     */
    fun bind(record: AudioRecordPort, emit: (EngineEvent) -> Unit)

    /** Reports the input again if what the platform says about the running [record] has changed. */
    fun refresh(record: AudioRecordPort)

    /** The input [record] delivers now; waits a moment while the platform has not said. */
    suspend fun actualInput(record: AudioRecordPort): ActualInput

    /** The input is about to be taken again after a pause that released it. */
    fun resumed() {}

    /** The recording paused: nothing is retried until [resumed] or [unpaused]. */
    fun paused() {}

    /** The recording goes on after a pause that kept the input. */
    fun unpaused() {}

    /** The system silences the microphone, as during a call: nothing is retried until [unsilenced]. */
    fun silenced() {}

    /** The system gave the microphone back after silencing it, as after a call. */
    fun unsilenced() {}

    /** The recording stopped: nothing is followed or brought up any more. */
    fun stopped() {}

    fun unbind()

    /** Removes everything this route set on the platform. Idempotent. */
    fun close()
}

/** Audio the device plays, as a second source. */
internal interface DeviceTrackSource {
    fun support(sources: AudioSources): Support

    /**
     * Opens the capture of [sources], reporting its end through [onStopped]; throws [CaptureRefusedException] when
     * these sources cannot be captured.
     */
    fun open(sources: AudioSources, onStopped: () -> Unit): DeviceTrack
}

internal interface DeviceTrack {
    val spec: PlaybackCaptureSpec

    fun close()
}
