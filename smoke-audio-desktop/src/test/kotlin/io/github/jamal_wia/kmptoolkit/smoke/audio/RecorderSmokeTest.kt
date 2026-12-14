package io.github.jamal_wia.kmptoolkit.smoke.audio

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

    /** `fLaC`, a last STREAMINFO block and its total-samples field (36 bits from the low half of byte 21). */
    private fun flac(frames: Long): ByteArray = ByteArray(42).also { image ->
        "fLaC".toByteArray().copyInto(image)
        image[4] = 0x80.toByte()
        image[7] = 34
        image[21] = (0xF0 or (frames ushr 32).toInt()).toByte()
        for (i: Int in 0 until 4) image[22 + i] = (frames ushr (8 * (3 - i))).toByte()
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
    fun flacFramesUseAllThirtySixBits() {
        assertEquals(0x3_0000_0141L, flacFrames(flac(0x3_0000_0141L)))
    }

    @Test
    fun anUnfinishedFlacHasNoFrames() {
        assertNull(flacFrames(flac(0)))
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
        assertTrue(judgeRecording(0, wav(0), flac(0)) is EngineOutcome.Failed)
    }
}
