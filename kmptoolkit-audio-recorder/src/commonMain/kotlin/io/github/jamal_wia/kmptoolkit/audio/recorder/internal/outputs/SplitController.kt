package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs

import io.github.jamal_wia.kmptoolkit.audio.recorder.SplitPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavCodec
import kotlin.time.Duration

/** Frames in [duration] at [sampleRate], rounded down; unbounded for an infinite duration. */
internal fun framesIn(duration: Duration, sampleRate: Int): Long =
    if (duration.isInfinite()) {
        Long.MAX_VALUE
    } else {
        duration.inWholeMilliseconds.coerceAtMost(Long.MAX_VALUE / sampleRate) * sampleRate / 1000
    }

/**
 * When a part of a file output is full. A duration limit is exact for every format. A byte limit is exact for WAV
 * ([wavFrameLimit]); for an encoded file it is applied to the size seen after each write, leaving room for one more
 * step of the size of the largest one seen.
 */
internal class SplitController(
    private val maxFrames: Long,
    private val maxBytes: Long?,
) {
    private var lastSize: Long = 0
    private var largestStep: Long = 0
    private var bytesFull: Boolean = false

    /** Frames that still fit into a part holding [partFrames]; 0 when it is full. */
    fun room(partFrames: Long): Long = if (bytesFull) 0 else (maxFrames - partFrames).coerceAtLeast(0)

    /** The size of the current part after a write; only for formats whose size is not known from the frames. */
    fun written(size: Long) {
        largestStep = maxOf(largestStep, size - lastSize)
        lastSize = size
        if (maxBytes != null && size + largestStep > maxBytes) bytesFull = true
    }

    fun newPart() {
        lastSize = 0
        largestStep = 0
        bytesFull = false
    }

    companion object {
        /** The most frames a WAV part may hold under [split] and the format limit [maxDataBytes]. */
        fun wavFrameLimit(format: PcmFormat, split: SplitPolicy?, maxDataBytes: Long): Long {
            val block: Int = WavCodec.blockAlign(format)
            var limit: Long = maxDataBytes / block
            val maxBytes: Long? = split?.maxBytes
            if (maxBytes != null) {
                // An odd block size can need one pad byte after the data.
                val pad: Int = block and 1
                limit = minOf(limit, (maxBytes - WavCodec.headerBytes(format) - pad) / block)
            }
            split?.maxDuration?.let { limit = minOf(limit, framesIn(it, format.sampleRate)) }
            return limit.coerceAtLeast(1)
        }

        fun of(format: PcmFormat, split: SplitPolicy?, wav: Boolean, maxDataBytes: Long): SplitController =
            if (wav) {
                SplitController(wavFrameLimit(format, split, maxDataBytes), maxBytes = null)
            } else {
                SplitController(
                    maxFrames = split?.maxDuration?.let { framesIn(it, format.sampleRate) } ?: Long.MAX_VALUE,
                    maxBytes = split?.maxBytes,
                )
            }
    }
}
