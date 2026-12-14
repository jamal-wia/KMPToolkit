package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp

/** A stretch in which one track had no audio and silence was mixed in instead. */
internal class MixGap(val track: Int, val position: Long, val frames: Long)

/** One mixed stretch starting at [position], with the gaps of the tracks inside it. */
internal class Mixed(val position: Long, val samples: FloatArray, val gaps: List<MixGap>)

/**
 * Adds two tracks frame by frame by their position, each counted from its own first frame. A position is mixed when
 * both tracks have passed it, or, so that a silent track cannot stall the other, when one is more than
 * [maxSkewFrames] ahead; what the late track then lacks is zeros and is reported as a gap. Audio that arrives for a
 * position already mixed is dropped, it was reported as missing. The sum is limited to [-1, 1]. One owner.
 */
internal class TrackMixer(
    private val channelCount: Int,
    private val maxSkewFrames: Int,
) {
    private class Pending {
        /** Audio from the mix position on. */
        var samples: FloatArray = FloatArray(0)

        /** Frames still to be dropped because their positions were mixed without them. */
        var late: Long = 0
    }

    private val tracks: List<Pending> = listOf(Pending(), Pending())
    private var position: Long = 0

    /** [gapFrames] are frames the platform lost before these: zeros that keep the positions. */
    fun add(track: Int, samples: FloatArray, gapFrames: Long = 0): Mixed? {
        val pending: Pending = tracks[track]
        var audio: FloatArray = samples
        if (gapFrames > 0) {
            val gap: Int = gapFrames.coerceAtMost(Int.MAX_VALUE / 4L / channelCount).toInt()
            audio = FloatArray(gap * channelCount + samples.size)
            samples.copyInto(audio, gap * channelCount)
        }
        val skipped: Int = minOf(pending.late, (audio.size / channelCount).toLong()).toInt()
        pending.late -= skipped
        pending.samples = join(pending.samples, audio, skipped * channelCount)
        val lengths: List<Int> = tracks.map { it.samples.size / channelCount }
        return mix(maxOf(lengths.min(), lengths.max() - maxSkewFrames))
    }

    /** What is left when the recording ends; the shorter track is padded. */
    fun drain(): Mixed? = mix(tracks.maxOf { it.samples.size / channelCount })

    private fun join(old: FloatArray, added: FloatArray, from: Int): FloatArray {
        val joined = FloatArray(old.size + added.size - from)
        old.copyInto(joined)
        added.copyInto(joined, old.size, from)
        return joined
    }

    private fun mix(frames: Int): Mixed? {
        if (frames <= 0) return null
        val output = FloatArray(frames * channelCount)
        val gaps = mutableListOf<MixGap>()
        tracks.forEachIndexed { number, pending ->
            val present: Int = minOf(frames, pending.samples.size / channelCount)
            for (i in 0 until present * channelCount) output[i] += pending.samples[i]
            if (present < frames) {
                gaps += MixGap(number, position + present, (frames - present).toLong())
                pending.late += frames - present
            }
            pending.samples = pending.samples.copyOfRange(present * channelCount, pending.samples.size)
        }
        for (i in output.indices) output[i] = output[i].coerceIn(-1f, 1f)
        val mixed = Mixed(position, output, gaps)
        position += frames
        return mixed
    }
}
