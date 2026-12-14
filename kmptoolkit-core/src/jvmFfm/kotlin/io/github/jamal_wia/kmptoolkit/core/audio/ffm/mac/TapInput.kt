package io.github.jamal_wia.kmptoolkit.core.audio.ffm.mac

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_DOUBLE
import java.lang.foreign.ValueLayout.JAVA_FLOAT
import java.lang.foreign.ValueLayout.JAVA_INT

/** What a process tap delivers: 32-bit float. How the channels lie in buffers is told by each cycle. */
internal class TapFormat(val sampleRate: Int, val channelCount: Int)

private const val FLAG_FLOAT: Int = 1

/** The tap format an `AudioStreamBasicDescription` tells, `null` when it is not 32-bit float PCM. */
internal fun tapFormat(description: MemorySegment): TapFormat? {
    val flags: Int = description.get(JAVA_INT, 12)
    val channels: Int = description.get(JAVA_INT, 28)
    val rate: Int = description.get(JAVA_DOUBLE, 0).toInt()
    val float: Boolean = description.get(JAVA_INT, 8) == fourCc("lpcm") && flags and FLAG_FLOAT != 0 &&
        description.get(JAVA_INT, 32) == 32
    if (!float || channels < 1 || rate < 1) return null
    return TapFormat(rate, channels)
}

/**
 * How many input streams of an aggregate are the tap's: those beyond the ones of the device under it. `null` when
 * there is none, so that the device's own inputs, microphones among them, are never taken for the tap.
 */
internal fun tapStreamCount(aggregateStreams: Int, deviceStreams: Int): Int? =
    (aggregateStreams - deviceStreams).takeIf { it >= 1 }

/**
 * Takes the tap's samples out of the `AudioBufferList` of an input cycle, where they are the last [buffers] buffers,
 * after whatever inputs the device under the aggregate has. Each buffer tells how many channels it interleaves.
 * Real-time thread: [interleaving] is allocated up front.
 */
internal class TapInput(private val format: TapFormat, private val buffers: Int, arena: Arena) {
    private val interleaving: MemorySegment =
        arena.allocate(MAX_FRAMES_PER_SLICE * format.channelCount * 4L, 16L)

    /** The interleaved samples of the last [read]. */
    var samples: MemorySegment = MemorySegment.NULL
        private set

    /** @return the frames in [samples], 0 when the cycle carries none or not the channels of the format. */
    fun read(list: MemorySegment): Int {
        val count: Int = list.reinterpret(8L).get(JAVA_INT, 0)
        if (count < buffers) return 0
        val all: MemorySegment = list.reinterpret(8L + count * 16L)
        var frames: Int = MAX_FRAMES_PER_SLICE
        var channel = 0
        for (index: Int in count - buffers until count) {
            val at: Long = 8L + index * 16L
            val channels: Int = all.get(JAVA_INT, at)
            val bytes: Int = all.get(JAVA_INT, at + 4L)
            val data: MemorySegment = all.get(ADDRESS, at + 8L)
            if (data == MemorySegment.NULL || channels < 1 || channel + channels > format.channelCount) return 0
            // One buffer of all channels is already what is wanted.
            if (channels == format.channelCount) {
                samples = data.reinterpret(bytes.toLong())
                return bytes / (channels * 4)
            }
            frames = minOf(frames, bytes / (channels * 4))
            interleave(data.reinterpret(bytes.toLong()), channel, channels, frames)
            channel += channels
        }
        if (channel != format.channelCount) return 0
        samples = interleaving
        return frames
    }

    private fun interleave(source: MemorySegment, first: Int, channels: Int, frames: Int) {
        for (frame: Int in 0 until frames) {
            for (channel: Int in 0 until channels) {
                val to: Long = (frame * format.channelCount + first + channel).toLong()
                val from: Long = (frame * channels + channel).toLong()
                interleaving.setAtIndex(JAVA_FLOAT, to, source.getAtIndex(JAVA_FLOAT, from))
            }
        }
    }
}

/**
 * An `AudioHardwareIOProcStreamUsage`: of the [streams] input streams of a device only the last [used] are for
 * [procedure], so that the others, microphones among them, are not run.
 */
internal fun streamUsage(arena: Arena, procedure: MemorySegment, streams: Int, used: Int): MemorySegment =
    arena.allocate(12L + streams * 4L, 8L).also {
        it.set(ADDRESS, 0, procedure)
        it.set(JAVA_INT, 8, streams)
        for (stream: Int in 0 until streams) {
            it.set(JAVA_INT, 12L + stream * 4L, if (stream >= streams - used) 1 else 0)
        }
    }
