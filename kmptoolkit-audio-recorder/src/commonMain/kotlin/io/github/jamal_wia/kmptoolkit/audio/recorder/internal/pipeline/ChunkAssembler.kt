package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline

/**
 * Re-chunks one track into blocks of exactly [chunkFrames] frames and keeps its position. A gap or the end of the
 * recording closes the current chunk early, so `next.startFrame == prev.startFrame + prev.frameCount + next.dropped`
 * always holds. One owner: the pipeline coroutine.
 */
internal class ChunkAssembler(
    private val chunkFrames: Int,
    private val channelCount: Int,
    private val sampleRate: Int,
    private val emit: (samples: FloatArray, startFrame: Long, droppedFrames: Long, captureTimeNanos: Long?) -> Unit,
) {
    private var buffer: FloatArray = FloatArray(chunkFrames * channelCount)
    private var filled: Int = 0
    private var startFrame: Long = 0
    private var startNanos: Long? = null
    private var dropped: Long = 0

    /** Position of the next frame, losses included. */
    var position: Long = 0
        private set

    fun gap(frames: Long) {
        flush()
        dropped += frames
        position += frames
    }

    fun append(samples: FloatArray, captureTimeNanos: Long?) {
        val frames: Int = samples.size / channelCount
        var taken = 0
        while (taken < frames) {
            if (filled == 0) {
                startFrame = position
                startNanos = captureTimeNanos?.plus(framesToNanos(taken, sampleRate))
            }
            val count: Int = minOf(frames - taken, chunkFrames - filled)
            samples.copyInto(buffer, filled * channelCount, taken * channelCount, (taken + count) * channelCount)
            filled += count
            taken += count
            position += count
            if (filled == chunkFrames) flush()
        }
    }

    /** Hands out what has been collected, however short. */
    fun flush() {
        if (filled == 0) return
        val samples: FloatArray =
            if (filled == chunkFrames) buffer else buffer.copyOf(filled * channelCount)
        if (filled == chunkFrames) buffer = FloatArray(chunkFrames * channelCount)
        filled = 0
        val lost: Long = dropped
        dropped = 0
        emit(samples, startFrame, lost, startNanos)
    }
}
