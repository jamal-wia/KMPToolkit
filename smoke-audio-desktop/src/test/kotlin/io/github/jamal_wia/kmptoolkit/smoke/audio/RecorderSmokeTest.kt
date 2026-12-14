package io.github.jamal_wia.kmptoolkit.smoke.audio

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecorderSmokeTest {

    /** 16-bit mono WAV with an odd-sized chunk before `data`, as a writer may pad. */
    private fun wav(frames: Int): ByteArray {
        val buffer: ByteBuffer = ByteBuffer.allocate(12 + 24 + 12 + 8 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(buffer.capacity() - 8).put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
        buffer.put("junk".toByteArray()).putInt(3).put(ByteArray(4))
        buffer.put("data".toByteArray()).putInt(frames * 2)
        return buffer.array()
    }

    /**
     * `fLaC`, a STREAMINFO block of zeros (its total is not read) and one mono 16-bit verbatim frame per block size,
     * each with its two checksums. The last samples of a frame look like the start of another.
     */
    private fun flac(vararg blocks: Int): ByteArray {
        val image = ByteArrayOutputStream()
        image.write("fLaC".toByteArray())
        image.write(byteArrayOf(0x80.toByte(), 0, 0, 34))
        image.write(ByteArray(34))
        blocks.forEachIndexed { index: Int, size: Int ->
            val head = byteArrayOf(
                0xFF.toByte(), 0xF8.toByte(), 0x70, 0x08, index.toByte(), ((size - 1) shr 8).toByte(), (size - 1).toByte(),
            )
            val frame = ByteArrayOutputStream()
            frame.write(head)
            frame.write(crc(head, 0, head.size, 0x07, 8))
            frame.write(0x02)
            val samples = ByteArray(size * 2) { (it % 7).toByte() }
            samples[samples.size - 2] = 0xFF.toByte()
            samples[samples.size - 1] = 0xF8.toByte()
            frame.write(samples)
            val bytes: ByteArray = frame.toByteArray()
            val footer: Int = crc(bytes, 0, bytes.size, 0x8005, 16)
            image.write(bytes)
            image.write(footer shr 8)
            image.write(footer)
        }
        return image.toByteArray()
    }

    @Test
    fun wavFramesComeFromTheDataChunk() {
        assertEquals(321L, wavFrames(wav(321)))
    }

    @Test
    fun aCutWavHasNoFrames() {
        assertNull(wavFrames(wav(321).copyOf(100)))
        assertNull(wavFrames(ByteArray(44)))
    }

    @Test
    fun theChecksumsAreTheOnesFlacNames() {
        val check: ByteArray = "123456789".toByteArray()
        assertEquals(0xF4, crc(check, 0, check.size, 0x07, 8))
        assertEquals(0xFEE8, crc(check, 0, check.size, 0x8005, 16))
    }

    @Test
    fun flacFramesAreCountedFromTheAudioFrames() {
        assertEquals(321L, flacFrames(flac(200, 100, 21)))
    }

    @Test
    fun aDamagedOrCutFlacHasNoFrames() {
        val whole: ByteArray = flac(200, 100)
        assertNull(flacFrames(whole.copyOf(whole.size - 1)))
        assertNull(flacFrames(whole.copyOf().also { it[80] = (it[80] + 1).toByte() }))
        assertNull(flacFrames(whole.copyOf(42)))
        assertNull(flacFrames(ByteArray(42)))
    }

    @Test
    fun equalLengthsPass() {
        assertTrue(judgeRecording(321, wav(321), flac(321)) is EngineOutcome.Passed)
    }

    @Test
    fun aFileShorterThanTheRecordingFails() {
        assertTrue(judgeRecording(321, wav(320), flac(321)) is EngineOutcome.Failed)
        assertTrue(judgeRecording(321, wav(321), flac(320)) is EngineOutcome.Failed)
        assertTrue(judgeRecording(0, wav(0), flac()) is EngineOutcome.Failed)
    }

    @Test
    fun `an opus file counts from its last position less the pre-skip`() {
        assertEquals(960L, opusFrames(opusFile(last = 4)))
        assertNull(opusFrames(opusFile(last = 0)), "a stream without its end")
        assertNull(opusFrames(opusFile(last = 4).dropLast(1).toByteArray()), "a cut file")
    }

    /** A head page and one audio page, positions 312 pre-skip and 1272. */
    private fun opusFile(last: Int): ByteArray {
        fun page(flags: Int, granule: Long, body: ByteArray): ByteArray {
            val page = ByteArray(28 + body.size)
            "OggS".forEachIndexed { index, char -> page[index] = char.code.toByte() }
            page[5] = flags.toByte()
            for (byte in 0 until 8) page[6 + byte] = (granule shr (8 * byte)).toByte()
            page[26] = 1
            page[27] = body.size.toByte()
            body.copyInto(page, 28)
            return page
        }
        val head = ByteArray(19)
        head[10] = (312 and 0xFF).toByte()
        head[11] = (312 shr 8).toByte()
        return page(2, 0, head) + page(last, 1272, ByteArray(10))
    }
}

