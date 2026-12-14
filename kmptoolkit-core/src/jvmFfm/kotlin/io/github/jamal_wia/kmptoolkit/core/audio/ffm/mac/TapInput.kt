package io.github.jamal_wia.kmptoolkit.core.audio.ffm.mac

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_DOUBLE
import java.lang.foreign.ValueLayout.JAVA_FLOAT
import java.lang.foreign.ValueLayout.JAVA_INT

/** What a process tap delivers: 32-bit float, in one buffer of all channels or in one buffer for each. */
internal class TapFormat(val sampleRate: Int, val channelCount: Int, val interleaved: Boolean) {
    /** How many buffers of an input cycle are the tap's. */
    val buffers: Int get() = if (interleaved) 1 else channelCount
}

private const val FLAG_FLOAT: Int = 1
private const val FLAG_NON_INTERLEAVED: Int = 0x20

/** The tap format an `AudioStreamBasicDescription` tells, `null` when it is not 32-bit float PCM. */
internal fun tapFormat(description: MemorySegment): TapFormat? {
    val flags: Int = description.get(JAVA_INT, 12)
    val channels: Int = description.get(JAVA_INT, 28)
    val rate: Int = description.get(JAVA_DOUBLE, 0).toInt()
    val float: Boolean = description.get(JAVA_INT, 8) == fourCc("lpcm") && flags and FLAG_FLOAT != 0 &&
        description.get(JAVA_INT, 32) == 32
    if (!float || channels < 1 || rate < 1) return null
    return TapFormat(rate, channels, interleaved = flags and FLAG_NON_INTERLEAVED == 0)
}

/**
 * Takes the tap's samples out of the `AudioBufferList` of an input cycle, where they are the last buffers, after
 * whatever inputs the device under the aggregate has. Real-time thread: [interleaving] is allocated up front.
 */
internal class TapInput(private val format: TapFormat, arena: Arena) {
    private val interleaving: MemorySegment =
        arena.allocate(MAX_FRAMES_PER_SLICE * format.channelCount * 4L, 16L)

    /** The interleaved samples of the last [read]. */
    var samples: MemorySegment = MemorySegment.NULL
        private set

    /** @return the frames in [samples], 0 when the cycle carries none. */
    fun read(list: MemorySegment): Int {
        val count: Int = list.reinterpret(8L).get(JAVA_INT, 0)
        if (count < format.buffers) return 0
        val buffers: MemorySegment = list.reinterpret(8L + count * 16L)
        val first: Int = count - format.buffers
        if (format.interleaved) {
            val bytes: Int = buffers.get(JAVA_INT, 8L + first * 16L + 4L)
            val data: MemorySegment = buffers.get(ADDRESS, 8L + first * 16L + 8L)
            if (data == MemorySegment.NULL) return 0
            samples = data.reinterpret(bytes.toLong())
            return bytes / (format.channelCount * 4)
        }
        var frames: Int = MAX_FRAMES_PER_SLICE
        for (channel: Int in 0 until format.channelCount) {
            val bytes: Int = buffers.get(JAVA_INT, 8L + (first + channel) * 16L + 4L)
            val data: MemorySegment = buffers.get(ADDRESS, 8L + (first + channel) * 16L + 8L)
            if (data == MemorySegment.NULL) return 0
            frames = minOf(frames, bytes / 4)
            val source: MemorySegment = data.reinterpret(bytes.toLong())
            for (frame: Int in 0 until minOf(frames, bytes / 4)) {
                val at: Long = (frame * format.channelCount + channel).toLong()
                interleaving.setAtIndex(JAVA_FLOAT, at, source.getAtIndex(JAVA_FLOAT, frame.toLong()))
            }
        }
        samples = interleaving
        return frames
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
