@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp

import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.CombinedSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.TrackLayout
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineCallResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineSink
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.PermissionState
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.flow.StateFlow

/** The microphone is track 0, the device audio track 1. */
private const val MICROPHONE: Int = 0
private const val DEVICE: Int = 1

/**
 * The one engine a platform factory hands to the recorder: it opens the microphone engine, the device-audio engine
 * or, for combined sources, both, and turns the two into tracks 0 and 1 or into one mix. Each engine only ever sees a
 * request naming its own source.
 *
 * A platform without device audio passes its refusing engine as [device].
 */
internal class CombinedInputEngine(
    private val microphone: AudioInputEngine,
    private val device: AudioInputEngine,
) : AudioInputEngine {
    /** The engines of the open input, the microphone first when there is one. */
    private var open: List<AudioInputEngine> = emptyList()
    private var mixing: MixingSink? = null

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
        )
    }

    override suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult {
        val sources: AudioSources = spec.request.sources
        mixing = null
        if (sources !is CombinedSources) {
            val engine: AudioInputEngine = single(sources)
            open = listOf(engine)
            return engine.open(spec, sink)
        }
        val layout: TrackLayout = sources.combinedLayout
        val mixer: MixingSink? =
            if (layout is TrackLayout.Mixed) MixingSink(sink, spec.request, layout, spec.generation) else null
        mixing = mixer
        val target: EngineSink = mixer ?: sink
        val first: EngineOpenResult = microphone.open(
            EngineOpenSpec(spec.request.withSources(sources.microphone), spec.generation),
            TrackSink(target, MICROPHONE, mixed = mixer != null),
        )
        if (first !is EngineOpenResult.Opened) return first
        val second: EngineOpenResult = device.open(
            EngineOpenSpec(spec.request.withSources(sources.deviceAudio), spec.generation),
            TrackSink(target, DEVICE, mixed = mixer != null),
        )
        if (second !is EngineOpenResult.Opened) {
            microphone.close()
            return second
        }
        val rate: Int? = first.format.resampledFrom
        if (rate != second.format.resampledFrom) {
            // One converter serves both tracks, so they have to arrive at one rate.
            microphone.close()
            device.close()
            return EngineOpenResult.Refused(
                RecorderError.UnsupportedFormat(
                    spec.request.format,
                    Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED),
                ),
            )
        }
        mixer?.sampleRate = rate ?: spec.request.format.sampleRate
        open = listOf(microphone, device)
        val format: ActualFormat = first.format
        return EngineOpenResult.Opened(format, first.input, first.processing)
    }

    override fun start(): EngineCallResult = all({ it.start() }, undo = { it.stop() })

    override fun pause(): EngineCallResult = all({ it.pause() }, undo = { it.resume() })

    override fun resume(): EngineCallResult = all({ it.resume() }, undo = { it.pause() })

    override fun stop() {
        open.forEach { it.stop() }
        mixing?.drain()
    }

    override fun close() {
        open.forEach { it.close() }
        open = emptyList()
        mixing = null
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

    private fun RecordingRequest.withSources(sources: AudioSources): RecordingRequest = RecordingRequest(
        outputs, sources, format, processing, id, interruption, deviceLoss, pause, preRoll, trigger, split,
        monitoring, level, storage, minimumFreeSpaceBytes,
    )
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
        val aboutInput: Boolean = event is EngineEvent.InputChanged || event is EngineEvent.Silenced ||
            event is EngineEvent.ProcessingChanged
        // One mix starts once, with the microphone.
        if (this.track == DEVICE && (aboutInput || mixed && event == EngineEvent.FirstAudio)) return
        target.onEvent(generation, if (mixed) MICROPHONE else this.track, event)
    }
}

/**
 * Mixes the two tracks into track 0. The capture threads only hand work over: the mixer is run by one of them at a
 * time, in the order of arrival.
 */
private class MixingSink(
    private val sink: EngineSink,
    request: RecordingRequest,
    private val layout: TrackLayout.Mixed,
    private val generation: Long,
) : EngineSink {
    private val channelCount: Int = request.format.channelCount

    /** The rate the tracks arrive at; set before the engines are started. */
    var sampleRate: Int = request.format.sampleRate

    // Half a second is how far one track may run ahead before the other counts as missing.
    private val mixer: TrackMixer = TrackMixer(channelCount, maxSkewFrames = request.format.sampleRate / 2)
    private val serial: StateMachineLock = StateMachineLock()
    private var startNanos: Long? = null
    private var precision: CapturePrecision = CapturePrecision.FLOAT32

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
        if (generation != this.generation || channelCount != this.channelCount) return
        val gain: Float = if (track == MICROPHONE) layout.microphoneGain else layout.deviceGain
        val samples = FloatArray(frames * channelCount) { buffer[offset + it] * gain }
        serial.submit {
            if (track == MICROPHONE) {
                this.precision = precision
                if (startNanos == null) startNanos = captureTimeNanos
            }
            forward(mixer.add(track, samples, platformGapFrames))
        }
    }

    override fun onEvent(generation: Long, track: Int, event: EngineEvent) {
        serial.submit { sink.onEvent(generation, track, event) }
    }

    /** What one track has beyond the other, once the engines have stopped. */
    fun drain() {
        serial.submit { forward(mixer.drain()) }
    }

    private fun forward(mixed: Mixed?) {
        if (mixed == null) return
        val time: Long? = startNanos?.plus(mixed.position * 1_000_000_000L / sampleRate)
        sink.onAudio(
            generation, MICROPHONE, mixed.samples, 0, mixed.samples.size / channelCount, channelCount, precision,
            time, platformGapFrames = 0,
        )
    }
}
