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
        // A source with another channel count than the recording's is converted here, on every platform.
        val source: FloatArray = if (channelCount == this.channelCount) {
            buffer
        } else {
            convertChannels(buffer, offset, frames, channelCount, this.channelCount)
        }
        val start: Int = if (source === buffer) offset else 0
        val conversion: Conversion? = conversions.getOrNull(track)
        var time: Long? = captureTimeNanos
        var gap: Long = platformGapFrames
        val samples: FloatArray = if (conversion == null) {
            if (source === buffer) source.copyOfRange(start, start + frames * this.channelCount) else source
        } else {
            // The first frame that comes out now can be older than this block: the filter holds some back.
            time = captureTimeNanos?.minus(conversion.resampler.pendingNanos())
            gap = conversion.gap(platformGapFrames)
            conversion.resampler.process(source, start, frames)
        }
        if (samples.isEmpty() && gap <= 0) return
        quantizeInPlace(samples, 0, samples.size, format)
        if (track == 0 && monitoring.value) monitor(samples.copyOf())
        queue(track, samples, time, gap)
    }

    private fun queue(track: Int, samples: FloatArray, captureTimeNanos: Long?, platformGapFrames: Long) {
        if (!reservePlace()) {
            val frames: Long = (samples.size / channelCount).toLong()
            lost.update { it + (track to (it[track] ?: 0L) + frames + platformGapFrames) }
            return
        }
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

    /**
     * Takes one of the [capacity] places of the queue, `false` when none is free. The check and the count are one step:
     * two tracks deliver from two threads.
     */
    private fun reservePlace(): Boolean {
        while (true) {
            val taken: Int = queued.value
            if (taken >= capacity) return false
            if (queued.compareAndSet(taken, taken + 1)) return true
        }
    }

    override fun onEvent(generation: Long, track: Int, event: EngineEvent) {
        if (generation != this.generation || !open.value) return
        messages.trySend(PipelineMessage.Engine(track, event))
        onEvent(track, event)
    }
}

/**
 * [frames] interleaved frames of [from] channels as [to] channels: many to one is their average, one to many copies it.
 * Between two layouts of several channels the first ones are kept, and missing ones repeat them in turn.
 */
internal fun convertChannels(buffer: FloatArray, offset: Int, frames: Int, from: Int, to: Int): FloatArray {
    val result = FloatArray(frames * to)
    for (frame in 0 until frames) {
        val first: Int = offset + frame * from
        if (to == 1) {
            var sum = 0f
            for (channel in 0 until from) sum += buffer[first + channel]
            result[frame] = sum / from
        } else {
            for (channel in 0 until to) result[frame * to + channel] = buffer[first + channel % from]
        }
    }
    return result
}
