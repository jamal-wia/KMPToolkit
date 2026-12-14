package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp

import kotlin.math.abs
import io.github.jamal_wia.kmptoolkit.audio.recorder.LossCause

/** Audio a track lacks: [frames] frames from [offset], counted in frames from the start of the mixed block. */
internal class MixGap(
    val track: Int,
    val offset: Long,
    val frames: Long,
    val cause: LossCause,
    /** Padding of the uneven tail of a stopping input: not a loss worth telling. */
    val tail: Boolean = false,
)

/**
 * Frames between a block of a track and the first block of the anchoring one, positive when this block is the later
 * one: by capture time when both engines give it, otherwise by the arrival times.
 */
internal fun alignmentOffset(
    sampleRate: Int,
    captureNanos: Long?,
    startedArrivalNanos: Long,
    anchorCaptureNanos: Long?,
    anchorArrivalNanos: Long,
): Long {
    val difference: Long = if (captureNanos != null && anchorCaptureNanos != null) {
        captureNanos - anchorCaptureNanos
    } else {
        startedArrivalNanos - anchorArrivalNanos
    }
    val half: Long = if (difference >= 0) NANOS_PER_SECOND / 2 else -NANOS_PER_SECOND / 2
    return (difference * sampleRate + half) / NANOS_PER_SECOND
}

private const val NANOS_PER_SECOND: Long = 1_000_000_000L

/**
 * Whether the capture times of the first blocks of two tracks can be used to line them up. Times further apart than
 * two seconds are taken to come from different clocks: believing them would write that much silence.
 */
internal fun captureTimesComparable(captureNanos: Long, anchorCaptureNanos: Long): Boolean =
    abs(captureNanos - anchorCaptureNanos) <= 2 * NANOS_PER_SECOND

/**
 * One mixed stretch starting at [position], with what the tracks lack in it. A stall of a source is told once, with
 * the stretch in which it ended, so its offset can be negative.
 */
internal class Mixed(
    val position: Long,
    val samples: FloatArray,
    val gaps: List<MixGap>,
    val captureTimeNanos: Long?,
)

/**
 * Adds two tracks frame by frame.
 *
 * The tracks are aligned once, by the time of the first block of each: capture timestamps when both engines give
 * them, otherwise the arrival times. The later one is preceded by silence, the earlier one loses its head.
 *
 * A position is mixed when both tracks have passed it, or, so that a silent track cannot stall the other, when one is
 * more than [maxSkewFrames] of audio ahead ([startWaitFrames] while the other has delivered nothing yet); what the late
 * track then lacks is zeros. Such a stall is reported as one gap when the track delivers again, or at [drain]. A
 * track that comes back is aligned anew by the time of its block, so a source that delivers nothing while it is silent
 * loses nothing afterwards; only audio captured for positions already mixed is dropped. The sum is limited to
 * [-1, 1]. One owner.
 */
internal class TrackMixer(
    private val channelCount: Int,
    private val sampleRate: Int,
    private val maxSkewFrames: Int,
    private val startWaitFrames: Int = maxSkewFrames,
    private val gains: FloatArray = floatArrayOf(1f, 1f),
) {
    /** Audio, or with [samples] `null` that many frames of silence; [cause] is set until the silence is reported. */
    private class Segment(var frames: Long, val samples: FloatArray?, var cause: LossCause?) {
        var used: Int = 0
    }

    private class Track {
        val segments: ArrayDeque<Segment> = ArrayDeque()
        var total: Long = 0
        var audio: Long = 0

        /** Frames still to be dropped because their positions were mixed without them. */
        var late: Long = 0
        var delivered: Boolean = false

        /** The mix went on without it: its next block is placed by its time again. */
        var stalled: Boolean = false

        /** The open stall: where it began and how long it is, `0` frames when there is none. */
        var stallStart: Long = 0
        var stallFrames: Long = 0
    }

    private class Anchor(val track: Int, val captureNanos: Long?, val arrivalNanos: Long, val position: Long)

    private val tracks: List<Track> = listOf(Track(), Track())
    private var position: Long = 0
    private var anchor: Anchor? = null

    /** Set to false by the other track's first block when its capture time cannot belong to the same clock. */
    private var comparable: Boolean? = null

    /**
     * Audio of [track], which the caller gives up: it may be changed.
     *
     * @param captureNanos the platform time of the first frame, `null` when the engine does not tell.
     * @param arrivalNanos when the block arrived, on any monotonic clock.
     * @param gapFrames frames lost before these: silence that keeps the positions, reported with [cause].
     * @param droppedFrames frames the pipeline itself dropped before those, silence too.
     */
    fun add(
        track: Int,
        samples: FloatArray,
        captureNanos: Long? = null,
        arrivalNanos: Long = 0,
        gapFrames: Long = 0,
        cause: LossCause = LossCause.PlatformOverrun,
        droppedFrames: Long = 0,
    ): List<Mixed> {
        val state: Track = tracks[track]
        val frames: Int = samples.size / channelCount
        var gap: Long = gapFrames
        var dropped: Long = droppedFrames
        if (state.stalled) {
            // Positions mixed without it already stand for whatever it says was lost.
            if (frames == 0) return mix(ready(), drained = false)
            state.stalled = false
            gap = 0
            dropped = 0
            align(track, frames, captureNanos, arrivalNanos)
        } else if (!state.delivered) {
            state.delivered = true
            align(track, frames, captureNanos, arrivalNanos)
        }
        for (i in samples.indices) samples[i] *= gains[track]
        if (dropped > 0) push(state, Segment(dropped, null, LossCause.IngestOverflow))
        if (gap > 0) push(state, Segment(gap, null, cause))
        if (frames > 0) push(state, Segment(frames.toLong(), samples, null))
        return mix(ready(), drained = false)
    }

    /** What is left when the input stops; the shorter track is padded. */
    fun drain(): List<Mixed> {
        val result: List<Mixed> = mix(tracks.maxOf { it.total }, drained = true)
        val open: MutableList<MixGap> = mutableListOf()
        tracks.forEachIndexed { number, track -> closeStall(number, track, position, open) }
        return if (open.isEmpty()) result else result + Mixed(position, FloatArray(0), open, null)
    }

    /** After [drain]: the next blocks are aligned anew, continuing at the position reached. */
    fun reset() {
        anchor = null
        comparable = null
        for (track in tracks) {
            track.segments.clear()
            track.total = 0
            track.audio = 0
            track.late = 0
            track.delivered = false
            track.stalled = false
            track.stallFrames = 0
        }
    }

    private fun align(track: Int, frames: Int, captureNanos: Long?, arrivalNanos: Long) {
        val first: Anchor? = anchor
        // The arrival is after the last frame of the block.
        val started: Long = arrivalNanos - nanosOf(frames.toLong())
        if (first == null) {
            anchor = Anchor(track, captureNanos, started, position)
            return
        }
        if (comparable == null && track != first.track && captureNanos != null && first.captureNanos != null) {
            comparable = captureTimesComparable(captureNanos, first.captureNanos)
        }
        val offset: Long = alignmentOffset(
            sampleRate,
            captureNanos.takeIf { comparable != false },
            started,
            first.captureNanos,
            first.arrivalNanos,
        )
        val state: Track = tracks[track]
        // Where this track starts, seen from the position mixed so far.
        val start: Long = first.position + offset - position
        if (start > 0) {
            push(state, Segment(start, null, LossCause.SourceStalled))
        } else {
            // Either it started before the other one, or the mix has already gone past its start.
            state.late = -start
        }
    }

    private fun push(track: Track, segment: Segment) {
        val skipped: Long = minOf(track.late, segment.frames)
        track.late -= skipped
        if (skipped == segment.frames) return
        segment.frames -= skipped
        segment.used = skipped.toInt()
        track.segments.addLast(segment)
        track.total += segment.frames
        if (segment.samples != null) track.audio += segment.frames
    }

    private fun ready(): Long {
        val skew: Int = if (tracks.all { it.delivered }) maxSkewFrames else startWaitFrames
        var ready: Long = tracks.minOf { it.total }
        for (track in tracks) {
            if (track.audio > skew) ready = maxOf(ready, track.total - skew)
        }
        return ready
    }

    private fun mix(frames: Long, drained: Boolean): List<Mixed> {
        val result: MutableList<Mixed> = mutableListOf()
        // Bounded pieces: an interruption of an hour is a gap, not one array.
        val piece: Long = maxOf(sampleRate, 1).toLong()
        var left: Long = frames
        while (left > 0) {
            val step: Int = minOf(left, piece).toInt()
            result += mixPiece(step, drained)
            left -= step
        }
        return result
    }

    private fun mixPiece(frames: Int, drained: Boolean): Mixed {
        val output = FloatArray(frames * channelCount)
        val gaps: MutableList<MixGap> = mutableListOf()
        tracks.forEachIndexed { number, track ->
            var done = 0
            while (done < frames && track.segments.isNotEmpty()) {
                val segment: Segment = track.segments.first()
                val step: Int = minOf(segment.frames, (frames - done).toLong()).toInt()
                val samples: FloatArray? = segment.samples
                if (samples == null) {
                    if (segment.cause == LossCause.SourceStalled) {
                        extendStall(track, position + done, step.toLong())
                    } else {
                        closeStall(number, track, position + done, gaps)
                        segment.cause?.let { gaps += MixGap(number, done.toLong(), segment.frames, it) }
                        segment.cause = null
                    }
                    segment.used = 0
                } else {
                    closeStall(number, track, position + done, gaps)
                    val from: Int = segment.used * channelCount
                    for (i in 0 until step * channelCount) output[done * channelCount + i] += samples[from + i]
                    segment.used += step
                    track.audio -= step
                }
                segment.frames -= step
                track.total -= step
                done += step
                if (segment.frames == 0L) track.segments.removeFirst()
            }
            if (done < frames) {
                // The uneven tail of a stopping input is no loss, a track that never delivered is.
                if (drained && track.delivered) {
                    closeStall(number, track, position + done, gaps)
                    gaps += MixGap(number, done.toLong(), (frames - done).toLong(), LossCause.SourceStalled, true)
                } else {
                    extendStall(track, position + done, (frames - done).toLong())
                    track.stalled = track.delivered
                }
            }
        }
        for (i in output.indices) output[i] = output[i].coerceIn(-1f, 1f)
        val first: Anchor? = anchor
        val time: Long? = first?.captureNanos?.plus(nanosOf(position - first.position))
        val mixed = Mixed(position, output, gaps, time)
        position += frames
        return mixed
    }

    private fun extendStall(track: Track, at: Long, frames: Long) {
        if (track.stallFrames == 0L) track.stallStart = at
        track.stallFrames += frames
    }

    /** Tells the open stall of [track], which ends at the position [end], relative to the stretch being mixed. */
    private fun closeStall(number: Int, track: Track, end: Long, gaps: MutableList<MixGap>) {
        if (track.stallFrames == 0L) return
        // A stall still open at the end stops where the uneven tail began.
        val start: Long = minOf(track.stallStart, end)
        gaps += MixGap(number, start - position, track.stallFrames, LossCause.SourceStalled)
        track.stallFrames = 0
    }

    private fun nanosOf(frames: Long): Long = frames * SECOND / sampleRate

    private companion object {
        const val SECOND: Long = 1_000_000_000L
    }
}
