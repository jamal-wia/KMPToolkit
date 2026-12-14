package io.github.jamal_wia.kmptoolkit.core.audio.ffm.mac

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_DOUBLE
import java.lang.foreign.ValueLayout.JAVA_FLOAT
import java.lang.foreign.ValueLayout.JAVA_INT
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val INTERLEAVED_FLOAT: Int = 1 or 8

class TapInputTest {

    private fun Arena.description(flags: Int, channels: Int = 2, bits: Int = 32): MemorySegment =
        allocate(40L, 8L).also {
            it.set(JAVA_DOUBLE, 0, 48_000.0)
            it.set(JAVA_INT, 8, fourCc("lpcm"))
            it.set(JAVA_INT, 12, flags)
            it.set(JAVA_INT, 28, channels)
            it.set(JAVA_INT, 32, bits)
        }

    private class Buffer(val channels: Int, val samples: FloatArray?)

    private fun Arena.list(vararg buffers: Buffer): MemorySegment {
        val list: MemorySegment = allocate(8L + buffers.size * 16L, 8L)
        list.set(JAVA_INT, 0, buffers.size)
        buffers.forEachIndexed { index, buffer ->
            list.set(JAVA_INT, 8L + index * 16L, buffer.channels)
            val samples: FloatArray = buffer.samples ?: return@forEachIndexed
            list.set(JAVA_INT, 8L + index * 16L + 4L, samples.size * 4)
            list.set(ADDRESS, 8L + index * 16L + 8L, allocateFrom(JAVA_FLOAT, *samples))
        }
        return list
    }

    private fun TapInput.floats(frames: Int, channels: Int): FloatArray =
        samples.asSlice(0, frames * channels * 4L).toArray(JAVA_FLOAT)

    @Test
    fun onlyFloatSamplesAreTaken() {
        Arena.ofConfined().use { arena ->
            assertEquals(2, tapFormat(arena.description(INTERLEAVED_FLOAT))!!.channelCount)
            assertNull(tapFormat(arena.description(4 or 8)))
            assertNull(tapFormat(arena.description(INTERLEAVED_FLOAT, bits = 64)))
        }
    }

    @Test
    fun theLastBufferIsTheInterleavedTap() {
        Arena.ofConfined().use { arena ->
            val input = TapInput(TapFormat(48_000, 2), buffers = 1, arena)

            val frames: Int = input.read(
                arena.list(Buffer(1, floatArrayOf(9f, 9f)), Buffer(2, floatArrayOf(1f, 2f, 3f, 4f))),
            )

            assertEquals(2, frames)
            assertContentEquals(floatArrayOf(1f, 2f, 3f, 4f), input.floats(2, 2))
        }
    }

    @Test
    fun aBufferForEachChannelIsInterleaved() {
        Arena.ofConfined().use { arena ->
            val input = TapInput(TapFormat(48_000, 2), buffers = 2, arena)

            val frames: Int = input.read(
                arena.list(Buffer(1, null), Buffer(1, floatArrayOf(1f, 3f)), Buffer(1, floatArrayOf(2f, 4f))),
            )

            assertEquals(2, frames)
            assertContentEquals(floatArrayOf(1f, 2f, 3f, 4f), input.floats(2, 2))
        }
    }

    @Test
    fun aCycleWithoutTheChannelsOfTheFormatCarriesNothing() {
        Arena.ofConfined().use { arena ->
            val input = TapInput(TapFormat(48_000, 2), buffers = 1, arena)

            assertEquals(0, input.read(arena.list(Buffer(1, floatArrayOf(1f)))))
            assertEquals(0, input.read(arena.list(Buffer(4, floatArrayOf(1f, 2f, 3f, 4f)))))
            assertEquals(0, input.read(arena.list(Buffer(2, null))))
            assertEquals(0, input.read(arena.list()))
        }
    }

    @Test
    fun theTapStreamsAreThoseBeyondTheDeviceOnes() {
        assertEquals(1, tapStreamCount(aggregateStreams = 2, deviceStreams = 1))
        assertEquals(2, tapStreamCount(aggregateStreams = 2, deviceStreams = 0))
        assertNull(tapStreamCount(aggregateStreams = 1, deviceStreams = 1))
    }

    @Test
    fun streamsBeforeTheTapsAreSwitchedOff() {
        Arena.ofConfined().use { arena ->
            val usage: MemorySegment = streamUsage(arena, MemorySegment.NULL, streams = 3, used = 1)

            assertEquals(3, usage.get(JAVA_INT, 8))
            assertContentEquals(intArrayOf(0, 0, 1), usage.asSlice(12L, 12L).toArray(JAVA_INT))
        }
    }
}
