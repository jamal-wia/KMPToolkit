package io.github.jamal_wia.kmptoolkit.sample.lab

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioChunk
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavCodec

/** One received chunk, reduced to where it was and a hash of its sample bits: ten minutes fit in a few hundred KB. */
private class Segment(val track: Int, val startFrame: Long, val frames: Int, val hash: Long)

/** One WAV part of one track: the whole file and the position of its first frame. */
public class WavPart(public val track: Int, public val startFrame: Long, public val bytes: ByteArray)

/** The outcome of comparing what the stream delivered with what the WAV files hold. */
public data class StreamVerdict(
    public val compared: Int,
    public val mismatched: Int,
    public val notInFile: Int,
    public val droppedFrames: Long,
) {
    public val matches: Boolean get() = compared > 0 && mismatched == 0 && notInFile == 0

    override fun toString(): String =
        "stream vs WAV: ${if (matches) "SAME VALUES" else "DIFFERENT"} (chunks compared $compared, mismatched " +
            "$mismatched, not in file $notInFile, dropped frames $droppedFrames)"
}

/**
 * Checks rows A1/I1 of the device checklist: the live stream and the lossless file carry the same sound, value for
 * value. Not thread safe: its owner serialises [add] and [compare].
 */
public class StreamCheck {
    private val segments: MutableList<Segment> = mutableListOf()

    public var droppedFrames: Long = 0
        private set

    public val chunks: Int get() = segments.size

    public fun reset() {
        segments.clear()
        droppedFrames = 0
    }

    public fun add(chunk: AudioChunk) {
        droppedFrames += chunk.droppedFrames
        segments.add(Segment(chunk.track, chunk.startFrame, chunk.frameCount, hash(chunk.samples)))
    }

    /** Compares every chunk with the frames at the same positions of [parts], which hold samples of [format]. */
    public fun compare(parts: List<WavPart>, format: PcmFormat): StreamVerdict {
        var compared = 0
        var mismatched = 0
        var notInFile = 0
        val headerBytes: Int = WavCodec.headerBytes(format)
        val frameBytes: Int = bytesPerSample(format.sampleFormat) * format.channelCount
        for (segment in segments) {
            val samples: FloatArray? = read(parts, segment, format, headerBytes, frameBytes)
            if (samples == null) {
                notInFile++
                continue
            }
            compared++
            if (hash(samples) != segment.hash) mismatched++
        }
        return StreamVerdict(compared, mismatched, notInFile, droppedFrames)
    }

    /** The frames of [segment], which may span two parts of a split recording; null if the files do not hold them. */
    private fun read(
        parts: List<WavPart>,
        segment: Segment,
        format: PcmFormat,
        headerBytes: Int,
        frameBytes: Int,
    ): FloatArray? {
        val channels: Int = format.channelCount
        val samples = FloatArray(segment.frames * channels)
        var filled = 0
        while (filled < segment.frames) {
            val frame: Long = segment.startFrame + filled
            val part: WavPart = parts.firstOrNull { part: WavPart ->
                part.track == segment.track && frame >= part.startFrame &&
                    frame < part.startFrame + (part.bytes.size - headerBytes) / frameBytes
            } ?: return null
            val inPart: Int = (frame - part.startFrame).toInt()
            val available: Int = (part.bytes.size - headerBytes) / frameBytes - inPart
            val count: Int = minOf(available, segment.frames - filled)
            decodeSamples(part.bytes, headerBytes + inPart * frameBytes, samples, filled * channels, count * channels, format)
            filled += count
        }
        return samples
    }

    private fun hash(samples: FloatArray): Long {
        var hash: Long = -3750763034362895579L // FNV-1a 64 offset basis
        for (sample in samples) {
            hash = (hash xor sample.toRawBits().toLong()) * 1099511628211L
        }
        return hash
    }
}

private fun bytesPerSample(format: SampleFormat): Int = when (format) {
    SampleFormat.INT16 -> 2
    SampleFormat.INT24 -> 3
    SampleFormat.FLOAT32 -> 4
}

/** Little-endian PCM of [format] at byte [from] of [bytes] into [count] floats of [target] from [at]. */
public fun decodeSamples(bytes: ByteArray, from: Int, target: FloatArray, at: Int, count: Int, format: PcmFormat) {
    val size: Int = bytesPerSample(format.sampleFormat)
    for (index in 0 until count) {
        var bits = 0
        for (byte in 0 until size) {
            bits = bits or ((bytes[from + index * size + byte].toInt() and 0xFF) shl (8 * byte))
        }
        target[at + index] = when (format.sampleFormat) {
            SampleFormat.INT16 -> bits.toShort() / 32768f
            SampleFormat.INT24 -> ((bits shl 8) shr 8) / 8388608f
            SampleFormat.FLOAT32 -> Float.fromBits(bits)
        }
    }
}

/**
 * The frequency of the first channel by rising zero crossings, for row I1's 1 kHz tone. Null when the chunk holds
 * fewer than two crossings (silence, or too short).
 */
public fun dominantFrequency(samples: FloatArray, channelCount: Int, sampleRate: Int): Float? {
    var first = -1
    var last = -1
    var crossings = 0
    var frame = 1
    while (frame * channelCount < samples.size) {
        if (samples[(frame - 1) * channelCount] < 0f && samples[frame * channelCount] >= 0f) {
            if (first < 0) first = frame
            last = frame
            crossings++
        }
        frame++
    }
    return if (crossings < 2) null else (crossings - 1) * sampleRate.toFloat() / (last - first)
}
