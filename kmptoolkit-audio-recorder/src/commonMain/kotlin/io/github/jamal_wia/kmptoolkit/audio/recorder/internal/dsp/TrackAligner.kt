package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp

import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.FrameBlock

/**
 * Gives the blocks of two separate tracks positions on one time line, so that their files can be lined up.
 *
 * The first block of each track is placed by its capture time against that of the first block seen at all; the
 * following ones are contiguous with it, losses included. An engine without capture timestamps on the
 * platform clock cannot be lined up:
 * its track starts at the line's start, because silence in a lossless file is not to be guessed from delivery times.
 * Nothing is padded or cut here: the pipeline does that where the block is recorded. One owner.
 */
internal class TrackAligner(private val sampleRate: Int) {
    private val next: Array<Long?> = arrayOfNulls(TRACKS)
    private var anchorNanos: Long? = null
    private var base: Long = 0

    /** [block] with its position, or `null` for a report of loss before the track delivered anything. */
    fun place(block: FrameBlock): FrameBlock? {
        val known: Long? = next[block.track]
        val start: Long = if (known != null) {
            known + block.platformGapFrames + block.ingestLostFrames
        } else {
            if (block.frameCount == 0) return null
            firstStart(block)
        }
        next[block.track] = start + block.frameCount
        return if (known != null) block.at(start) else block.withoutLosses().at(start)
    }

    /** The tracks are aligned anew by their next blocks; the line goes on at [position]. */
    fun reset(position: Long) {
        anchorNanos = null
        base = position
        next.fill(null)
    }

    private fun firstStart(block: FrameBlock): Long {
        // A capture time of another clock lines nothing up.
        val capture: Long = block.captureTimeNanos?.takeIf { captureTimeOnClock(it, block.arrivalNanos) } ?: return base
        val first: Long = anchorNanos ?: capture.also { anchorNanos = it }
        return base + alignmentOffset(sampleRate, capture, 0, first, 0)
    }

    private companion object {
        const val TRACKS: Int = 2
    }
}
