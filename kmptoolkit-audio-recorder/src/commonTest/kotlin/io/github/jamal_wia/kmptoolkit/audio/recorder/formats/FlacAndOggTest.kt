@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.formats

import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac.FlacEncoder
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac.flacCrc16
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac.flacCrc8
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac.Md5
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg.OggPageWriter
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg.oggCrc
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg.opusHead
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg.opusTags
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileWriter
import io.github.jamal_wia.kmptoolkit.files.getOrNull
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private fun hex(bytes: ByteArray): String =
    bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

private fun FakeFileAccess.writer(path: String): FileWriter {
    writeAtomically(path, ByteArray(0))
    return checkNotNull(openWriter(path).getOrNull())
}

class FlacEncoderTest {
    private val files: FakeFileAccess = recordingsDirectory()

    private fun encode(
        samples: IntArray,
        channels: Int,
        format: SampleFormat,
        level: Int = 5,
        step: Int = 1_000,
        finish: Boolean = true,
        rate: Int = 16_000,
    ): ByteArray {
        val scale: Float = if (format == SampleFormat.INT16) 32_768f else 8_388_608f
        val floats = FloatArray(samples.size) { samples[it] / scale }
        val writer: FileWriter = files.writer("/rec/a.flac")
        val opened = FlacEncoder.open(writer, PcmFormat(rate, channels, format), level)
        val encoder: FlacEncoder = assertIs<EncoderResult.Success<FlacEncoder>>(opened).value
        var from = 0
        while (from < samples.size / channels) {
            val frames: Int = minOf(step, samples.size / channels - from)
            assertIs<EncoderResult.Success<Unit>>(encoder.encode(floats, from * channels, frames))
            from += frames
        }
        if (finish) assertIs<EncoderResult.Success<Unit>>(encoder.finish())
        writer.close()
        return files.bytes("/rec/a.flac")
    }

    private fun assertRoundTrip(samples: IntArray, channels: Int, format: SampleFormat, level: Int = 5): Decoded {
        val decoded: Decoded = decodeFlac(encode(samples, channels, format, level))
        assertContentEquals(samples, decoded.samples)
        assertEquals((samples.size / channels).toLong(), decoded.totalFrames)
        val width: Int = if (format == SampleFormat.INT16) 2 else 3
        val pcm = ByteArray(samples.size * width) { (samples[it / width] shr (8 * (it % width))).toByte() }
        if (samples.isNotEmpty()) assertContentEquals(Md5().apply { update(pcm) }.digest(), decoded.md5)
        return decoded
    }

    /** A rough tone made with whole numbers only, so it is the same everywhere. */
    private fun wave(frames: Int, amplitude: Int, seed: Int): IntArray {
        val random = Random(seed)
        var value = 0
        var slope = amplitude / 16
        return IntArray(frames) {
            if (abs(value + slope) > amplitude) slope = -slope
            value += slope
            (value + random.nextInt(-3, 4)).coerceIn(-amplitude, amplitude)
        }
    }

    @Test
    fun sixteenBitSignalsDecodeExactlyAtEveryLevel() {
        for (level in listOf(0, 3, 5, 8)) {
            assertRoundTrip(wave(10_000, 20_000, level), 1, SampleFormat.INT16, level)
        }
    }

    @Test
    fun stereoTwentyFourBitAndNoiseAndExtremesDecodeExactly() {
        val random = Random(7)
        val noise = IntArray(2 * 5_000) { random.nextInt(-8_388_608, 8_388_608) }
        assertRoundTrip(noise, 2, SampleFormat.INT24)
        val square = IntArray(4_096 + 17) { if (it / 50 % 2 == 0) 8_388_607 else -8_388_608 }
        assertRoundTrip(square, 1, SampleFormat.INT24, level = 8)
        assertRoundTrip(IntArray(9_000) { 0 }, 1, SampleFormat.INT16)
        assertRoundTrip(intArrayOf(-123), 1, SampleFormat.INT16)
        assertRoundTrip(IntArray(4_097) { it % 7 }, 1, SampleFormat.INT16)
    }

    @Test
    fun predictorsAreUsed() {
        val types: Set<Int> = assertRoundTrip(wave(20_000, 30_000, 1), 1, SampleFormat.INT16, level = 8).types
        assertTrue(types.any { it >= 8 }, "types $types")
    }

    @Test
    fun aFileCutBeforeFinishKeepsEveryWholeFrame() {
        val samples: IntArray = wave(10_000, 1_000, 3)
        val decoded: Decoded = decodeFlac(encode(samples, 1, SampleFormat.INT16, finish = false))
        assertEquals(0, decoded.totalFrames)
        assertContentEquals(samples.copyOf(8_192), decoded.samples)
    }

    @Test
    fun theOutputDoesNotDependOnHowTheInputIsCut() {
        val samples: IntArray = wave(9_000, 12_000, 4)
        val one: ByteArray = encode(samples, 1, SampleFormat.INT16, step = 9_000)
        val many: ByteArray = encode(samples, 1, SampleFormat.INT16, step = 7)
        assertContentEquals(one, many)
    }

    @Test
    fun theSameInputGivesTheSameBytesOnEveryPlatform() {
        // The fingerprint of the whole file; a change of the bytes has to be deliberate.
        val file: ByteArray = encode(wave(9_000, 12_000, 4), 1, SampleFormat.INT16, level = 8)
        assertEquals("35d98264cc346f87a4a43a742705a026", hex(Md5().apply { update(file) }.digest()))
    }

    /** The catalogue check values of CRC-8/SMBUS and CRC-16/UMTS, independent of this library. */
    @Test
    fun crcCheckVectors() {
        val check: ByteArray = "123456789".encodeToByteArray()
        assertEquals(0xF4, flacCrc8(check, check.size))
        assertEquals(0xFEE8, flacCrc16(check, check.size))
    }

    /**
     * A stream a reference decoder has accepted: `ffmpeg -err_detect crccheck+bitstream+explode` decodes exactly these
     * bytes to the 48 samples below. 11 025 Hz has no frame header code, so the header spells the rate out (code 1101).
     */
    @Test
    fun theBytesMatchAStreamTheReferenceDecoderAccepted() {
        val samples = IntArray(48) { (it % 12 - 6) * 2_048 }
        val file: ByteArray = encode(samples, 1, SampleFormat.INT16, level = 8, rate = 11_025)
        assertEquals(
            "664c6143800000221000100000003100003102b110f000000030c773cfe60cb850b6bd4837b7ebe5b937" +
                "fff86d08002f2b115014d000d8001021c387e3fff8800100003870fc7fff10002000070e1f8fffe200040000e1c380f24d",
            hex(file),
        )
        assertContentEquals(samples, decodeFlac(file).samples)
    }

    @Test
    fun md5Vectors() {
        fun md5(text: String): String = hex(Md5().apply { update(text.encodeToByteArray()) }.digest())
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", md5(""))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", md5("abc"))
        assertEquals("57edf4a22be3c955ac49da2e2107b67a", md5("1234567890".repeat(8)))
    }
}

class OggTest {
    private val files: FakeFileAccess = recordingsDirectory()

    @Test
    fun crcVector() {
        assertEquals(0x89A1897F.toInt(), oggCrc("123456789".encodeToByteArray()))
    }

    @Test
    fun pagesCarryLacingGranulesAndSequenceNumbers() {
        val writer: FileWriter = files.writer("/rec/a.ogg")
        val ogg = OggPageWriter(writer, serialNumber = 0x01020304)
        ogg.writePacket(byteArrayOf(1, 2, 3), granulePosition = 0, flush = true)
        ogg.writePacket(ByteArray(510) { 9 }, granulePosition = 960, endOfStream = true)
        val bytes: ByteArray = files.bytes("/rec/a.ogg")
        val first: ByteArray = bytes.copyOfRange(0, 31)
        assertEquals("4f676753" + "00" + "02" + "0000000000000000" + "04030201" + "00000000", hex(first.copyOf(22)))
        assertEquals("01" + "03" + "010203", hex(first.copyOfRange(26, 31)))
        val second: ByteArray = bytes.copyOfRange(31, bytes.size)
        assertEquals("04" + "c003000000000000", hex(second.copyOfRange(5, 14)))
        assertEquals("01000000", hex(second.copyOfRange(18, 22)))
        assertEquals("03ffff00", hex(second.copyOfRange(26, 30)))
        for (page in listOf(first, second)) {
            val cleared: ByteArray = page.copyOf().also { it.fill(0, 22, 26) }
            val crc: Int = oggCrc(cleared)
            assertContentEquals(ByteArray(4) { (crc shr (8 * it)).toByte() }, page.copyOfRange(22, 26))
        }
    }

    @Test
    fun aPacketLongerThanAPageContinues() {
        val writer: FileWriter = files.writer("/rec/a.ogg")
        OggPageWriter(writer, 1).writePacket(ByteArray(255 * 256), granulePosition = 5, endOfStream = true)
        val bytes: ByteArray = files.bytes("/rec/a.ogg")
        val firstSize: Int = 27 + 255 + 255 * 255
        assertEquals("02" + "ffffffffffffffff", hex(bytes.copyOfRange(5, 14)))
        assertEquals("05" + "0500000000000000", hex(bytes.copyOfRange(firstSize + 5, firstSize + 14)))
        assertEquals("02ff00", hex(bytes.copyOfRange(firstSize + 26, firstSize + 29)))
    }

    @Test
    fun opusHeaderLayouts() {
        assertEquals("4f70757348656164" + "01" + "02" + "3801" + "80bb0000" + "000000", hex(opusHead(2, 312, 48_000)))
        assertEquals("4f70757354616773" + "02000000" + "6b74" + "00000000", hex(opusTags("kt")))
    }
}
