package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

/**
 * Finds audio the platform dropped because a record was read too slowly.
 *
 * The platform counts dropped frames in its frame position and hands them to nobody, so the position runs ahead of what
 * was read by more than the record can buffer. What is beyond the buffer was lost: a lower bound, short of the real
 * loss by at most what was waiting when the position was first seen. The platform keeps what was buffered and drops the
 * newest audio, so the loss belongs after the [bufferFrames] that were waiting, not before the block that reveals it.
 */
internal class OverrunDetector(private val bufferFrames: Long) {

    /** The platform position minus the frames accounted for, taken from the first position seen. */
    private var origin: Long? = null

    /** Lost frames found and not yet placed. */
    private var pending: Long = 0

    /** Frames buffered before the loss that are still to be read. */
    private var older: Long = 0

    /**
     * Takes one block of [frames] frames read after [accounted] frames (read or reported lost) with the platform at
     * [platformPosition], `null` when it does not say. Returns the frames lost right before this block.
     */
    fun lostBefore(platformPosition: Long?, accounted: Long, frames: Int): Long {
        var placed: Long = 0
        if (pending > 0) {
            if (older <= 0) {
                placed = pending
                pending = 0
            } else {
                older -= frames
            }
        }
        if (platformPosition == null) return placed
        val total: Long = accounted + placed + frames
        val from: Long = origin ?: (platformPosition - total).also { origin = it }
        val excess: Long = platformPosition - from - total - pending - bufferFrames
        if (excess > 0) {
            if (pending == 0L) older = bufferFrames - frames
            pending += excess
        }
        return placed
    }
}
