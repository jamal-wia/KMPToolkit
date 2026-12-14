package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline

import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.MixGap

/**
 * One block as the engine delivered it, already copied and quantised.
 *
 * @param platformGapFrames frames the platform lost right before this block.
 * @param ingestLostFrames frames the pipeline itself had to drop right before this block.
 */
internal class FrameBlock(
    val track: Int,
    val samples: FloatArray,
    val channelCount: Int,
    val captureTimeNanos: Long?,
    val platformGapFrames: Long,
    val ingestLostFrames: Long,
    val arrivalNanos: Long = 0,
    /** What the tracks of a mix lack in this block, offsets from its first frame. */
    val mixGaps: List<MixGap> = emptyList(),
    /** Position of the first frame on the common time line of two separate tracks, else `null`. */
    val start: Long? = null,
) {
    val frameCount: Int get() = samples.size / channelCount

    /** The block without its first [frames] frames. Whatever was lost before it lies before the cut. */
    fun dropFirst(frames: Int, sampleRate: Int): FrameBlock = FrameBlock(
        track = track,
        samples = samples.copyOfRange(frames * channelCount, samples.size),
        channelCount = channelCount,
        captureTimeNanos = captureTimeNanos?.plus(framesToNanos(frames, sampleRate)),
        platformGapFrames = 0,
        ingestLostFrames = 0,
        arrivalNanos = arrivalNanos,
        // What the cut frames lacked is cut with them.
        mixGaps = mixGaps.filter { it.offset + it.frames > frames }
            .map { MixGap(it.track, it.offset - frames, it.frames, it.cause, it.tail) },
        start = start?.plus(frames),
    )

    /**
     * The block as the first one of a recording: nothing can be missing before frame 0. What a mixed source lacked
     * stays, the part before frame 0 is cut where it is reported.
     */
    fun withoutLosses(): FrameBlock = FrameBlock(
        track, samples, channelCount, captureTimeNanos, platformGapFrames = 0, ingestLostFrames = 0,
        arrivalNanos = arrivalNanos, mixGaps = mixGaps, start = start,
    )

    /** The block placed at [start] on the common time line. */
    fun at(start: Long): FrameBlock = FrameBlock(
        track, samples, channelCount, captureTimeNanos, platformGapFrames, ingestLostFrames, arrivalNanos,
        mixGaps, start,
    )
}

internal fun framesToNanos(frames: Int, sampleRate: Int): Long = frames * NANOS_PER_SECOND / sampleRate

private const val NANOS_PER_SECOND = 1_000_000_000L
