package io.github.jamal_wia.kmptoolkit.audio.recorder.formats

import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavCodec
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavError
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavWriter
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.errorOrNull
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.getOrNull
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.openWavWriter
import io.github.jamal_wia.kmptoolkit.files.ExistingFile
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.WriteOptions
import io.github.jamal_wia.kmptoolkit.files.getOrNull
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import io.github.jamal_wia.kmptoolkit.files.testing.FakeOperation
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

private fun hex(bytes: ByteArray): String =
    bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

private val MONO16 = PcmFormat(16_000, 1, SampleFormat.INT16)

internal fun recordingsDirectory(): FakeFileAccess = FakeFileAccess().also { it.createDirectory("/rec") }

internal fun FakeFileAccess.bytes(path: String): ByteArray = checkNotNull(readBytes(path, 1L shl 24).getOrNull())

class WavCodecTest {
    @Test
    fun canonicalHeaderVectors() {
        assertEquals(
            "52494646" + "24000000" + "57415645" + "666d7420" + "10000000" + "0100" + "0100" + "803e0000" +
                "007d0000" + "0200" + "1000" + "64617461" + "00000000",
            hex(WavCodec.header(MONO16, 0)),
        )
        val cd: ByteArray = WavCodec.header(PcmFormat(44_100, 1, SampleFormat.INT16), 3_200)
        assertEquals("a40c0000", hex(cd.copyOfRange(4, 8)))
        assertEquals("44ac0000" + "88580100", hex(cd.copyOfRange(24, 32)))
        assertEquals("800c0000", hex(cd.copyOfRange(40, 44)))
    }

    @Test
    fun extensibleHeaderVectors() {
        val guidTail = "000000001000800000aa00389b71"
        assertEquals(
            "52494646" + "42000000" + "57415645" + "666d7420" + "28000000" + "feff" + "0100" + "80bb0000" +
                "80320200" + "0300" + "1800" + "1600" + "1800" + "04000000" + "0100" + guidTail +
                "64617461" + "06000000",
            hex(WavCodec.header(PcmFormat(48_000, 1, SampleFormat.INT24), 6)),
        )
        assertEquals(
            "52494646" + "50000000" + "57415645" + "666d7420" + "28000000" + "feff" + "0200" + "80bb0000" +
                "00dc0500" + "0800" + "2000" + "1600" + "2000" + "03000000" + "0300" + guidTail +
                "66616374" + "04000000" + "01000000" + "64617461" + "08000000",
            hex(WavCodec.header(PcmFormat(48_000, 2, SampleFormat.FLOAT32), 8)),
        )
        val surround: ByteArray = WavCodec.header(PcmFormat(16_000, 6, SampleFormat.INT16), 12)
        assertEquals(68, surround.size)
        assertEquals("3f000000", hex(surround.copyOfRange(40, 44)))
    }

    @Test
    fun surroundHeadersOfSixSevenAndEightChannels() {
        // channels, byte rate, block align, channel mask
        for ((channels, rate, rest) in listOf(
            Triple(6, "00ee0200", "0c00" to "3f000000"),
            Triple(7, "006b0300", "0e00" to "3f010000"),
            Triple(8, "00e80300", "1000" to "3f060000"),
        )) {
            assertEquals(
                "52494646" + "3c000000" + "57415645" + "666d7420" + "28000000" + "feff" + "0$channels" + "00" +
                    "803e0000" + rate + rest.first + "1000" + "1600" + "1000" + rest.second + "0100" +
                    "000000001000800000aa00389b71" + "64617461" + "00000000",
                hex(WavCodec.header(PcmFormat(16_000, channels, SampleFormat.INT16), 0)),
                "$channels channels",
            )
        }
    }

    @Test
    fun conversionVectors() {
        val cases: List<Pair<Float, String>> = listOf(
            1f to "ff7f", 2f to "ff7f", Float.POSITIVE_INFINITY to "ff7f",
            -1f to "0080", -2f to "0080", Float.NEGATIVE_INFINITY to "0080",
            Float.NaN to "0000", 0f to "0000", -0f to "0000",
            0.5f to "0040", -0.5f to "00c0",
            16_383.5f / 32_768 to "0040", -16_383.5f / 32_768 to "00c0",
            3e-5f to "0100", 0.49999997f / 32_768 to "0000", 32_767.5f / 32_768 to "ff7f",
        )
        for ((input, expected) in cases) {
            val out = ByteArray(2)
            WavCodec.encodePcm16(floatArrayOf(input), destination = out)
            assertEquals(expected, hex(out), "input $input")
        }
    }

    @Test
    fun everySixteenBitValueRoundTrips() {
        val source = ByteArray(65_536 * 2)
        for (value in -32_768..32_767) {
            val at: Int = (value + 32_768) * 2
            source[at] = value.toByte()
            source[at + 1] = (value shr 8).toByte()
        }
        val floats = FloatArray(65_536)
        WavCodec.decodePcm16ToFloat(source, 0, floats.size, floats)
        val back = ByteArray(source.size)
        WavCodec.encodePcm16(floats, destination = back)
        assertContentEquals(source, back)
    }

    @Test
    fun encodingTouchesOnlyItsRangeAndRejectsBadRanges() {
        val destination = ByteArray(10) { 0x55 }
        assertEquals(6, WavCodec.encodePcm24(floatArrayOf(0f, 0.5f), 1, 1, destination, 3) * 2)
        assertEquals("555555" + "000040" + "55555555", hex(destination))
        assertFailsWith<IllegalArgumentException> { WavCodec.encodePcm16(FloatArray(4), 2, 3, ByteArray(64)) }
        assertFailsWith<IllegalArgumentException> { WavCodec.encodePcm16(FloatArray(4), destination = ByteArray(7)) }
        assertFailsWith<IllegalArgumentException> { WavCodec.header(MONO16, 1) }
        assertFailsWith<IllegalArgumentException> { WavCodec.header(MONO16, -2) }
    }

    @Test
    fun theSizeLimitNeverReachesTheSentinel() {
        assertEquals(0xFFFF_FFDAL, WavCodec.maxDataBytes(MONO16))
        assertEquals("feffffff", hex(WavCodec.header(MONO16, 0xFFFF_FFDAL).copyOfRange(4, 8)))
        assertEquals(0xFFFF_FFD8L, WavCodec.maxDataBytes(PcmFormat(48_000, 2, SampleFormat.INT16)))
    }
}

class WavWriterTest {
    private val files: FakeFileAccess = recordingsDirectory()

    private fun open(format: PcmFormat = MONO16, limit: Long? = null): WavWriter {
        val path = "/rec/a.wav"
        val result: WavResult<WavWriter> = if (limit == null) {
            openWavWriter(files, path, format)
        } else {
            openWavWriter(files, path, format, WriteOptions(), limit)
        }
        return checkNotNull(result.getOrNull())
    }

    private fun expected(format: PcmFormat, samples: FloatArray): ByteArray {
        val data = ByteArray(samples.size * 2)
        WavCodec.encodePcm16(samples, destination = data)
        return WavCodec.header(format, data.size.toLong()) + data
    }

    @Test
    fun theFileIsExactAfterEveryWrite() {
        val writer: WavWriter = open()
        val all = mutableListOf<Float>()
        for (round in 1..3) {
            val chunk = FloatArray(round * 5) { (it - 7) / 40f }
            assertIs<WavResult.Success<Unit>>(writer.write(chunk))
            all += chunk.toList()
            assertContentEquals(expected(MONO16, all.toFloatArray()), files.bytes("/rec/a.wav"))
        }
        assertEquals(30, writer.frames)
        assertIs<WavResult.Success<Unit>>(writer.finish())
        assertContentEquals(expected(MONO16, all.toFloatArray()), files.bytes("/rec/a.wav"))
    }

    @Test
    fun oddDataGetsAPadByteThatTheNextWriteOverwrites() {
        val format = PcmFormat(16_000, 1, SampleFormat.INT24)
        val writer: WavWriter = open(format)
        writer.write(floatArrayOf(0.5f))
        assertEquals(68 + 4, files.bytes("/rec/a.wav").size)
        writer.write(floatArrayOf(-0.5f))
        writer.finish()
        assertEquals(
            hex(WavCodec.header(format, 6)) + "000040" + "0000c0",
            hex(files.bytes("/rec/a.wav")),
        )
    }

    @Test
    fun floatFilesKeepTheFrameCountCurrent() {
        val format = PcmFormat(16_000, 2, SampleFormat.FLOAT32)
        val writer: WavWriter = open(format)
        writer.write(floatArrayOf(0.25f, -0.25f, 2f, Float.NaN))
        val bytes: ByteArray = files.bytes("/rec/a.wav")
        assertEquals("02000000", hex(bytes.copyOfRange(68, 72)))
        assertEquals("0000803e" + "000080be" + "0000803f" + "00000000", hex(bytes.copyOfRange(80, 96)))
    }

    @Test
    fun theFirstFailureSticksAndFinishKeepsWhatWasConfirmed() {
        val writer: WavWriter = open()
        writer.write(floatArrayOf(0.1f, 0.2f))
        files.failNext(FakeOperation.Write, FileError.NoSpace("/rec/a.wav"))
        val failure: WavError? = writer.write(floatArrayOf(0.3f)).errorOrNull()
        assertIs<FileError.NoSpace>(assertIs<WavError.File>(failure).error)
        assertEquals(failure, writer.write(floatArrayOf(0.4f)).errorOrNull())
        assertEquals(failure, writer.finish().errorOrNull())
        assertEquals(failure, writer.finish().errorOrNull())
        assertContentEquals(expected(MONO16, floatArrayOf(0.1f, 0.2f)), files.bytes("/rec/a.wav"))
        assertEquals(FileResult.Success(Unit), writer.abandon())
        assertNull(files.metadata("/rec/a.wav"))
    }

    @Test
    fun theLimitRefusesTheWholeWriteAndTheWriterGoesOn() {
        val writer: WavWriter = open(limit = 10)
        writer.write(FloatArray(4))
        assertEquals(WavError.SizeLimitReached(8, 10), writer.write(FloatArray(2)).errorOrNull())
        assertIs<WavResult.Success<Unit>>(writer.write(FloatArray(1)))
        assertIs<WavResult.Success<Unit>>(writer.finish())
        assertEquals(44 + 10, files.bytes("/rec/a.wav").size)
    }

    @Test
    fun lifecycleAndArguments() {
        val writer: WavWriter = open(PcmFormat(16_000, 2, SampleFormat.INT16))
        assertFailsWith<IllegalArgumentException> { writer.write(FloatArray(3)) }
        assertFailsWith<IllegalArgumentException> { writer.write(FloatArray(4), 2, 4) }
        assertIs<WavResult.Success<Unit>>(writer.finish())
        assertEquals(WavError.Closed, writer.write(FloatArray(2)).errorOrNull())
        assertEquals(FileResult.Success(Unit), writer.abandon())
        assertEquals(44, files.bytes("/rec/a.wav").size)
        val again: WavResult<WavWriter> =
            openWavWriter(files, "/rec/a.wav", MONO16, WriteOptions(existing = ExistingFile.Fail))
        assertIs<FileError.AlreadyExists>(assertIs<WavError.File>(again.errorOrNull()).error)
        val abandoned: WavWriter = open()
        abandoned.abandon()
        assertEquals(WavError.Closed, abandoned.finish().errorOrNull())
        assertNull(files.metadata("/rec/a.wav"))
    }

    @Test
    fun aFailedSizePatchAfterTheDataStillEndsInAnExactHeader() {
        val writer: WavWriter = open()
        writer.write(floatArrayOf(0.1f))
        var writes = 0
        files.beforeOperation = { operation, _ ->
            // The second write of the call is the first size field, after the audio.
            if (operation == FakeOperation.Write && ++writes == 2) throw IllegalStateException("interrupted patch")
        }
        assertIs<WavResult.Failure>(writer.write(floatArrayOf(0.2f)))
        // As a crash would leave it: the old sizes, the new audio behind them.
        assertContentEquals(expected(MONO16, floatArrayOf(0.1f)), files.bytes("/rec/a.wav").copyOf(46))
        assertEquals(48, files.bytes("/rec/a.wav").size)
        assertIs<WavResult.Failure>(writer.finish())
        assertContentEquals(expected(MONO16, floatArrayOf(0.1f, 0.2f)), files.bytes("/rec/a.wav"))
    }

    @Test
    fun aPathDeletedOrReplacedUnderTheWriterIsNotWrittenOrRecreated() {
        val deleted: WavWriter = open()
        files.delete("/rec/a.wav")
        assertIs<WavResult.Success<Unit>>(deleted.write(floatArrayOf(0.1f)))
        assertIs<WavResult.Success<Unit>>(deleted.finish())
        assertNull(files.metadata("/rec/a.wav"))

        val replaced: WavWriter = open()
        files.writeAtomically("/rec/a.wav", byteArrayOf(1, 2, 3))
        assertIs<WavResult.Success<Unit>>(replaced.write(floatArrayOf(0.1f)))
        assertIs<WavResult.Success<Unit>>(replaced.finish())
        assertContentEquals(byteArrayOf(1, 2, 3), files.bytes("/rec/a.wav"))
    }
}
