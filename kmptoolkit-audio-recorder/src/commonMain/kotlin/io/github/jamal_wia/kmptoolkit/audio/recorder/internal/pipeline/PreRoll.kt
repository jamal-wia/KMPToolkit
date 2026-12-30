package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline

import kotlin.math.abs
import kotlin.math.log10

/** The blocks kept while armed or waiting for sound, newest last, each track trimmed to a number of frames. */
internal class PreRollRing(private val sampleRate: Int) {
    private val tracks: MutableMap<Int, ArrayDeque<FrameBlock>> = mutableMapOf()
    private val sizes: MutableMap<Int, Long> = mutableMapOf()
    private val order: ArrayDeque<Int> = ArrayDeque()

    /** For tracks on a common time line: the position each one reached. */
    private val ends: MutableMap<Int, Long> = mutableMapOf()

    fun add(block: FrameBlock, limitFrames: Long) {
        tracks.getOrPut(block.track) { ArrayDeque() }.addLast(block)
        order.addLast(block.track)
        sizes[block.track] = (sizes[block.track] ?: 0L) + block.frameCount
        val start: Long? = block.start
        if (start == null) {
            trim(block.track, limitFrames)
        } else {
            ends[block.track] = start + block.frameCount
            trimAll(limitFrames)
        }
    }

    private fun trim(track: Int, limit: Long) {
        // A track that is behind on the common time line keeps less, so that both begin at the same instant.
        val behind: Long = ends[track]?.let { ends.values.max() - it } ?: 0L
        val limitFrames: Long = (limit - behind).coerceAtLeast(0)
        val blocks: ArrayDeque<FrameBlock> = tracks.getValue(track)
        var size: Long = sizes.getValue(track)
        while (size > limitFrames && blocks.isNotEmpty()) {
            val first: FrameBlock = blocks.first()
            val excess: Long = size - limitFrames
            if (first.frameCount <= excess) {
                blocks.removeFirst()
                order.removeAt(order.indexOf(track))
                size -= first.frameCount
            } else {
                blocks[0] = first.dropFirst(excess.toInt(), sampleRate)
                size = limitFrames
            }
        }
        sizes[track] = size
    }

    fun trimAll(limitFrames: Long) {
        for (track in tracks.keys.toList()) trim(track, limitFrames)
    }

    /** Empties the ring in arrival order. The first block of each track carries no loss: it is frame 0. */
    fun drain(): List<FrameBlock> {
        val started: MutableSet<Int> = mutableSetOf()
        val result: List<FrameBlock> = order.map { track ->
            val block: FrameBlock = tracks.getValue(track).removeFirst()
            if (started.add(track)) block.withoutLosses() else block
        }
        clear()
        return result
    }

    fun clear() {
        tracks.clear()
        sizes.clear()
        order.clear()
        ends.clear()
    }
}

/**
 * Fires when the peak of consecutive level windows stays above [thresholdDbfs] for [holdFrames]. Counted in frames,
 * so the outcome does not depend on how the audio was cut into blocks.
 */
internal class SoundTrigger(
    private val thresholdDbfs: Float,
    private val holdFrames: Long,
    private val windowFrames: Int,
) {
    private var inWindow: Int = 0
    private var peak: Float = 0f
    private var run: Long = 0

    /** Frames the ring has to keep beyond the pre-roll, so that the onset is not lost. */
    val retainFrames: Long get() = run + inWindow

    /**
     * Frames of [samples] up to and including the one that fired the trigger, or [NOT_FIRED].
     * [retainFrames] then counts the sound up to that frame.
     */
    fun feed(samples: FloatArray, channelCount: Int): Int {
        for (frame in 0 until samples.size / channelCount) {
            for (channel in 0 until channelCount) {
                peak = maxOf(peak, abs(samples[frame * channelCount + channel]))
            }
            if (++inWindow == windowFrames) {
                val loud: Boolean = 20f * log10(peak) > thresholdDbfs
                run = if (loud) run + inWindow else 0
                inWindow = 0
                peak = 0f
                if (loud && run >= holdFrames) return frame + 1
            }
        }
        return NOT_FIRED
    }

    fun reset() {
        inWindow = 0
        peak = 0f
        run = 0
    }

    companion object {
        const val NOT_FIRED: Int = -1
    }
}
