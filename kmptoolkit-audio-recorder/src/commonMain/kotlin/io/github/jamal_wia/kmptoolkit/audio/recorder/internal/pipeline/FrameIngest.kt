package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline

import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.Resampler
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineSink
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/** A recording has at most two tracks. */
private const val TRACKS: Int = 2

/**
 * The producer side of one recording: copies and quantises what the engine delivers, feeds the monitor and queues
 * everything, in order, for the pipeline coroutine. Never blocks. The queue holds at most [capacity] audio blocks;
 * a block that does not fit is counted and reported before the next one of its track that does.
 *
 * @param onEvent called after the event has been queued, on the engine's thread.
 */
@OptIn(ToolkitInternalApi::class)
internal class FrameIngest(
    private val generation: Long,
    private val format: SampleFormat,
    private val channelCount: Int,
    private val messages: Channel<PipelineMessage>,
    private val capacity: Int,
    private val monitor: (FloatArray) -> Unit,
    private val onEvent: (track: Int, event: EngineEvent) -> Unit,
    /** A monotonic clock, for the arrival time of each block. */
    private val arrivalNanos: () -> Long = { 0L },
) : EngineSink {
    private val open: MutableStateFlow<Boolean> = MutableStateFlow(true)
    private val queued: MutableStateFlow<Int> = MutableStateFlow(0)
    private val lost: MutableStateFlow<Map<Int, Long>> = MutableStateFlow(emptyMap())

    /** One per track, each used only by the thread that delivers its track; `null` when the rate is as asked. */
    private class Conversion(val inputRate: Int, val outputRate: Int, val resampler: Resampler) {
        /** Frames of gaps at the input rate so far: their converted total is rounded, not each gap. */
        private var gapFrames: Long = 0

        fun gap(frames: Long): Long {
            val before: Long = gapFrames * outputRate / inputRate
            gapFrames += frames
            return gapFrames * outputRate / inputRate - before
        }
    }

    private val conversions: Array<Conversion?> = arrayOfNulls(TRACKS)

    /**
     * The engine delivers [inputRate] instead of the requested [outputRate] on [track], on every one when `null`:
     * convert here, for every platform. Call after the engine opened and before it is started.
     */
    fun resample(inputRate: Int, outputRate: Int, track: Int? = null) {
        if (inputRate == outputRate) return
        for (number in 0 until TRACKS) {
            if (track != null && number != track) continue
            conversions[number] = Conversion(inputRate, outputRate, Resampler(inputRate, outputRate, channelCount))
        }
    }

    /** Queues what the resamplers still hold. Call once, after the engine has stopped delivering. */
    fun flushResampler() {
        for (track in 0 until TRACKS) {
            val conversion: Conversion = conversions[track] ?: continue
            conversions[track] = null
            val tail: FloatArray = conversion.resampler.flush()
            if (tail.isNotEmpty()) queue(track, tail, captureTimeNanos = null, platformGapFrames = 0)
        }
    }

    /** Whether the monitor hears the microphone now. */
    val monitoring: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /** Nothing is taken from the engine any more. */
    fun close() {
        open.value = false
    }

    /** The pipeline took one block off the queue. */
    fun taken() {
        queued.update { it - 1 }
    }

    /** What did not fit and has not been reported with a later block. */
    fun takeLost(): Map<Int, Long> = lost.getAndUpdate { emptyMap() }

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
        if (generation != this.generation || !open.value) return
        if (frames <= 0 && platformGapFrames <= 0) return
        // A block in another layout than agreed cannot be used; its frames are lost audio.
        if (channelCount != this.channelCount) {
            lost.update { it + (track to (it[track] ?: 0L) + frames + platformGapFrames) }
            return
        }
        val conversion: Conversion? = conversions.getOrNull(track)
        var time: Long? = captureTimeNanos
        var gap: Long = platformGapFrames
        val samples: FloatArray = if (conversion == null) {
            buffer.copyOfRange(offset, offset + frames * channelCount)
        } else {
            // The first frame that comes out now can be older than this block: the filter holds some back.
            time = captureTimeNanos?.minus(conversion.resampler.pendingNanos())
            gap = conversion.gap(platformGapFrames)
            conversion.resampler.process(buffer, offset, frames)
        }
        if (samples.isEmpty() && gap <= 0) return
        quantizeInPlace(samples, 0, samples.size, format)
        if (track == 0 && monitoring.value) monitor(samples.copyOf())
        queue(track, samples, time, gap)
    }

    private fun queue(track: Int, samples: FloatArray, captureTimeNanos: Long?, platformGapFrames: Long) {
        if (queued.value >= capacity) {
            val frames: Long = (samples.size / channelCount).toLong()
            lost.update { it + (track to (it[track] ?: 0L) + frames + platformGapFrames) }
            return
        }
        queued.update { it + 1 }
        val ingestLost: Long = lost.getAndUpdate { it - track }[track] ?: 0L
        messages.trySend(
            PipelineMessage.Audio(
                FrameBlock(
                    track, samples, channelCount, captureTimeNanos, platformGapFrames, ingestLost,
                    arrivalNanos = arrivalNanos(),
                ),
            ),
        )
    }

    override fun onEvent(generation: Long, track: Int, event: EngineEvent) {
        if (generation != this.generation || !open.value) return
        messages.trySend(PipelineMessage.Engine(track, event))
        onEvent(track, event)
    }
}
