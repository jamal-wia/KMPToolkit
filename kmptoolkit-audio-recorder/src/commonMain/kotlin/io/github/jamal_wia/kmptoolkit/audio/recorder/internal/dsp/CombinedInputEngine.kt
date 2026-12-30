@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp

import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.CombinedSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.TrackLayout
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineCallResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineSink
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.PermissionState
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.flow.StateFlow

/** The microphone is track 0, the device audio track 1. */
private const val MICROPHONE: Int = 0
private const val DEVICE: Int = 1

/**
 * The one engine a platform factory hands to the recorder: it opens the microphone engine, the device-audio engine
 * or, for combined sources, both, and delivers the two as tracks 0 and 1; the pipeline mixes them where the request
 * asks for one track. Each engine only ever sees a request naming its own source.
 *
 * A platform without device audio passes its refusing engine as [device].
 */
internal class CombinedInputEngine(
    private val microphone: AudioInputEngine,
    private val device: AudioInputEngine,
) : AudioInputEngine, PerTrackRates {
    override val silenceEndsRecording: Boolean get() = microphone.silenceEndsRecording

    /** The engines of the open input, the microphone first when there is one. */
    private var open: List<AudioInputEngine> = emptyList()

    override var trackRates: List<Int?>? = null
        private set

    override val devices: StateFlow<List<AudioDeviceInfo>> get() = microphone.devices

    override fun permission(): PermissionState = microphone.permission()

    override suspend fun support(request: RecordingRequest): SupportReport {
        val sources: AudioSources = request.sources
        if (sources !is CombinedSources) return single(sources).support(request)
        val mic: SupportReport = microphone.support(request.withSources(sources.microphone))
        val other: SupportReport = device.support(request.withSources(sources.deviceAudio))
        return SupportReport(
            format = worse(mic.format, other.format),
            sources = worse(mic.sources, other.sources),
            processing = mic.processing,
            codecs = mic.codecs,
            input = mic.input,
            monitoring = mic.monitoring,
            pauseKeepInput = worse(mic.pauseKeepInput, other.pauseKeepInput),
            silenceReporting = mic.silenceReporting,
            captureTimestamps = mic.captureTimestamps,
            // Pausing other apps would silence the very audio a platform source (a broadcast) captures.
            playback = if (sources.deviceAudio.deviceAudioScope == null &&
                request.playback?.otherApps.let { it != null && it != OtherAppsAudio.MIX }
            ) {
                Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
            } else {
                mic.playback
            },
            privacySensitive = mic.privacySensitive,
            inputSignals = mic.inputSignals,
        )
    }

    override suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult {
        val sources: AudioSources = spec.request.sources
        trackRates = null
        if (sources !is CombinedSources) {
            val engine: AudioInputEngine = single(sources)
            open = listOf(engine)
            return engine.open(spec, sink)
        }
        val mixed: Boolean = sources.combinedLayout is TrackLayout.Mixed
        val first: EngineOpenResult = microphone.open(
            EngineOpenSpec(spec.request.withSources(sources.microphone), spec.generation),
            TrackSink(sink, MICROPHONE, mixed),
        )
        if (first !is EngineOpenResult.Opened) return first
        val second: EngineOpenResult = device.open(
            EngineOpenSpec(spec.request.withSources(sources.deviceAudio), spec.generation),
            TrackSink(sink, DEVICE, mixed),
        )
        if (second !is EngineOpenResult.Opened) {
            microphone.close()
            return second
        }
        trackRates = listOf(first.format.resampledFrom, second.format.resampledFrom)
        open = listOf(microphone, device)
        return EngineOpenResult.Opened(
            first.format,
            first.input,
            first.processing,
            first.output,
            first.otherApps ?: second.otherApps,
        )
    }

    override fun start(): EngineCallResult = all({ it.start() }, undo = { it.stop() })

    override fun pause(): EngineCallResult = all({ it.pause() }, undo = { it.resume() })

    override fun resume(): EngineCallResult = all({ it.resume() }, undo = { it.pause() })

    override fun stop() {
        open.forEach { it.stop() }
    }

    override fun close() {
        open.forEach { it.close() }
        open = emptyList()
    }

    private fun single(sources: AudioSources): AudioInputEngine =
        if (sources is DeviceSources) device else microphone

    /** Both engines or neither. */
    private fun all(
        call: (AudioInputEngine) -> EngineCallResult,
        undo: (AudioInputEngine) -> Unit,
    ): EngineCallResult {
        val done: MutableList<AudioInputEngine> = mutableListOf()
        for (engine in open) {
            val result: EngineCallResult = call(engine)
            if (result is EngineCallResult.Failure) {
                done.forEach(undo)
                return result
            }
            done += engine
        }
        return EngineCallResult.Success
    }

    private fun worse(one: Support, other: Support): Support = when {
        one is Support.No -> one
        other is Support.No -> other
        one == Support.Unknown || other == Support.Unknown -> Support.Unknown
        else -> Support.Supported
    }

    /**
     * The request one engine is asked. The playback policy, the privacy flag and the signal concern the microphone
     * only: the device-audio engine is asked for none of them.
     */
    private fun RecordingRequest.withSources(sources: AudioSources): RecordingRequest {
        val microphone: Boolean = sources.microphoneInput != null
        return RecordingRequest(
            outputs, sources, format, processing, id, interruption, deviceLoss, pause, preRoll, trigger, split,
            monitoring, level, storage, minimumFreeSpaceBytes,
            playback = if (microphone) playback else null,
            privacySensitive = microphone && privacySensitive,
            inputSignal = if (microphone) inputSignal else InputSignal.AUTO,
            silencedGrace = silencedGrace,
        )
    }
}

/** Gives the audio of one engine its track number and drops what only the microphone may say. */
private class TrackSink(
    private val target: EngineSink,
    private val track: Int,
    private val mixed: Boolean,
) : EngineSink {
    override fun onAudio(
        generation: Long,
        track: Int,
        buffer: FloatArray,
        offset: Int,
        frames: Int,
        channelCount: Int,
        precision: CapturePrecision,
        captureTimeNanos: Long?,
        platformGapFrames: Long,
    ) {
        target.onAudio(
            generation, this.track, buffer, offset, frames, channelCount, precision, captureTimeNanos,
            platformGapFrames,
        )
    }

    override fun onEvent(generation: Long, track: Int, event: EngineEvent) {
        val aboutInput: Boolean = event is EngineEvent.InputChanged || event is EngineEvent.OutputChanged || event is EngineEvent.Silenced ||
            event is EngineEvent.ProcessingChanged
        // One mix starts once, with the microphone.
        if (this.track == DEVICE && (aboutInput || mixed && event == EngineEvent.FirstAudio)) return
        target.onEvent(generation, if (mixed) MICROPHONE else this.track, event)
    }
}
