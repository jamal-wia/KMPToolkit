package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline

import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineSink
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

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
) : EngineSink {
    private val open: MutableStateFlow<Boolean> = MutableStateFlow(true)
    private val queued: MutableStateFlow<Int> = MutableStateFlow(0)
    private val lost: MutableStateFlow<Map<Int, Long>> = MutableStateFlow(emptyMap())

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
        val samples: FloatArray = buffer.copyOfRange(offset, offset + frames * channelCount)
        quantizeInPlace(samples, 0, samples.size, format)
        if (track == 0 && monitoring.value) monitor(samples.copyOf())
        if (queued.value >= capacity) {
            lost.update { it + (track to (it[track] ?: 0L) + frames + platformGapFrames) }
            return
        }
        queued.update { it + 1 }
        val ingestLost: Long = lost.getAndUpdate { it - track }[track] ?: 0L
        messages.trySend(
            PipelineMessage.Audio(
                FrameBlock(track, samples, channelCount, captureTimeNanos, platformGapFrames, ingestLost),
            ),
        )
    }

    override fun onEvent(generation: Long, track: Int, event: EngineEvent) {
        if (generation != this.generation || !open.value) return
        messages.trySend(PipelineMessage.Engine(track, event))
        onEvent(track, event)
    }
}
