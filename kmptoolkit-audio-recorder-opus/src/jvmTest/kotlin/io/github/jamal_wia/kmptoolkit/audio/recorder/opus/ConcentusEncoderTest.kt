@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.opus

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.OpusApplication
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioEncoder
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderTarget
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileWriter
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import io.github.jamal_wia.kmptoolkit.files.testing.FakeOperation
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.concentus.OpusDecoder
import org.concentus.OpusApplication as ConcentusApplication

private const val SEED: Int = 20261214

/** The signal-to-noise floor of the round trip, in dB, at 128 kbit/s. */
private const val SNR_FLOOR_DB: Double = 30.0

/** VOIP filters and shapes speech, which moves a pure tone further from the input. */
private const val VOIP_SNR_FLOOR_DB: Double = 15.0

/** SHA-256 of the golden file; a change of the encoder library or of the container changes it. */
private const val GOLDEN: String = "0fc962a528ec4e9bf1ce34d95603db3e9a11769845c88c2285bb899cfd89d84f"

class ConcentusEncoderTest {

    private val rates: List<Int> = listOf(8000, 12000, 16000, 24000, 48000)

    private fun refused(code: UnsupportedCode): Support = Support.No(Unsupported(code))

    /** A sine per channel (1000 Hz and 1500 Hz), so that swapped channels do not pass. */
    private fun sine(rate: Int, channels: Int, frames: Int): FloatArray = FloatArray(frames * channels) { index ->
        val frequency: Int = if (index % channels == 0) 1000 else 1500
        (0.5 * sin(2 * PI * frequency * (index / channels) / rate)).toFloat()
    }

    /** Seeded noise over a triangle wave, made of integers only, so that every machine encodes the same input. */
    private fun golden(frames: Int): FloatArray {
        val random = Random(SEED)
        return FloatArray(frames) { index ->
            val phase: Int = index % 96
            val triangle: Int = (if (phase < 48) phase else 96 - phase) * 300 - 7200
            (triangle + random.nextInt(-2000, 2001)) / 32768f
        }
    }

    private class Decoded(val samples: ShortArray, val preSkip: Int, val pages: List<OggPage>)

    /** Decodes at 48 kHz and applies the pre-skip and the end trim of the container. */
    private fun decode(file: ByteArray, channels: Int): Decoded {
        val pages: List<OggPage> = oggPages(file)
        val packets: List<ByteArray> = oggPackets(pages)
        val preSkip: Int = little(packets[0], 10, 2).toInt()
        val decoder = OpusDecoder(48_000, channels)
        val all: MutableList<Short> = mutableListOf()
        val block = ShortArray(5760 * channels)
        for (packet in packets.drop(2)) {
            val frames: Int = decoder.decode(packet, 0, packet.size, block, 0, 5760, false)
            for (index in 0 until frames * channels) all += block[index]
        }
        val kept: List<Short> = all.subList(preSkip * channels, pages.last().granule.toInt() * channels)
        return Decoded(kept.toShortArray(), preSkip, pages)
    }

    @Test
    fun `the same input and settings give the same bytes everywhere`() {
        // 16 kHz: at 48 kHz and complexity 7 or more Concentus also runs its analysis in floating point, through
        // Math.pow and Math.log, whose last bit differs between processors and JDKs.
        val file: ByteArray = encode(golden(48_000), pcm(16_000, 1), Codec.Opus(bitRate = 32_000))
        val hash: String = MessageDigest.getInstance("SHA-256").digest(file).joinToString("") { "%02x".format(it) }

        assertEquals(GOLDEN, hash, "seed $SEED")
    }

    @Test
    fun `every rate channel count and application decodes to the input with its length`() {
        // Samples at 48 kHz the encoder's delay puts before the input.
        val preSkips: Map<OpusApplication, Int> =
            mapOf(OpusApplication.VOIP to 312, OpusApplication.AUDIO to 312, OpusApplication.LOW_DELAY to 120)
        for ((application, preSkip) in preSkips) {
            for (rate in rates) {
                for (channels in 1..2) {
                    val case = "$application, $rate Hz, $channels ch"
                    val frames: Int = rate + 137
                    val codec = Codec.Opus(128_000, application)
                    val file: ByteArray = encode(sine(rate, channels, frames), pcm(rate, channels), codec)

                    val decoded: Decoded = decode(file, channels)
                    assertEquals(preSkip, decoded.preSkip, case)
                    val expected48: Int = frames * (48_000 / rate)
                    assertEquals(expected48 * channels, decoded.samples.size, case)

                    val reference: FloatArray = sine(48_000, channels, expected48)
                    var signal = 0.0
                    var noise = 0.0
                    for (index in reference.indices) {
                        val wanted: Double = reference[index].toDouble()
                        val error: Double = wanted - decoded.samples[index] / 32768.0
                        signal += wanted * wanted
                        noise += error * error
                    }
                    val snr: Double = 10 * log10(signal / noise)
                    val floor: Double = if (application == OpusApplication.VOIP) VOIP_SNR_FLOOR_DB else SNR_FLOOR_DB
                    assertTrue(snr > floor, "$case: SNR $snr dB")
                }
            }
        }
    }

    @Test
    fun `the block size of the calls does not change the file`() {
        val input: FloatArray = golden(10_000)

        val whole: ByteArray = encode(input, pcm(16_000, 1), block = 10_000)

        assertContentEquals(whole, encode(input, pcm(16_000, 1), block = 1))
        assertContentEquals(whole, encode(input, pcm(16_000, 1), block = 321))
    }

    @Test
    fun `the container is an ogg opus stream with exact positions`() {
        val frames = 16_000 * 3 + 7
        val file: ByteArray = encode(sine(16_000, 1, frames), pcm(16_000, 1))

        val pages: List<OggPage> = oggPages(file)
        val packets: List<ByteArray> = oggPackets(pages)
        val head: ByteArray = packets[0]
        assertEquals("OpusHead", String(head, 0, 8, Charsets.US_ASCII))
        assertEquals(1, head[8].toInt(), "version")
        assertEquals(1, head[9].toInt(), "channels")
        val preSkip: Long = little(head, 10, 2)
        assertTrue(preSkip in 1..960, "pre-skip $preSkip")
        assertEquals(16_000L, little(head, 12, 4))
        assertEquals("OpusTags", String(packets[1], 0, 8, Charsets.US_ASCII))
        val vendorBytes: Int = little(packets[1], 8, 4).toInt()
        assertEquals("kmptoolkit (Concentus)", String(packets[1], 12, vendorBytes, Charsets.UTF_8))

        assertEquals(pages.indices.toList(), pages.map { it.sequence })
        assertTrue(pages.all { it.crcStored == it.crcComputed }, "page CRCs")
        assertEquals(2, pages.first().flags, "beginning of stream")
        assertEquals(4, pages.last().flags, "end of stream")
        assertTrue(pages.drop(1).dropLast(1).all { it.flags == 0 })
        val granules: List<Long> = pages.map { it.granule }
        assertEquals(granules.sorted(), granules)
        assertEquals(preSkip + frames * 3L, granules.last())
        // Audio pages before the last end on whole packets of 20 ms.
        assertTrue(granules.drop(2).dropLast(1).all { it % 960 == 0L }, "$granules")
    }

    @Test
    fun `an empty recording is still a complete stream`() {
        val file: ByteArray = encode(FloatArray(0), pcm(48_000, 1))

        assertEquals(0, decode(file, 1).samples.size)
        assertEquals(4, oggPages(file).last().flags)
    }

    @Test
    fun `samples outside the range and not a number do not break the encoder`() {
        val input = floatArrayOf(Float.NaN, 2f, -2f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)

        val file: ByteArray = encode(FloatArray(4800) { input[it % input.size] }, pcm(48_000, 1))

        assertEquals(4800, decode(file, 1).samples.size)
    }

    @Test
    fun `input on which concentus itself fails is still encoded to its full length`() {
        // A full-scale pattern of five samples, found by fuzzing: clipped input can do the same.
        val pattern = shortArrayOf(0, 32767, -32768, 32767, -32768)
        val input = FloatArray(48_000 * 2) { pattern[it % pattern.size] / 32768f }
        val bare = ConcentusEncoderPort.configured(Codec.Opus(), pcm(48_000, 1))
        val packet = ByteArray(4000)
        assertFailsWith<AssertionError> {
            repeat(100) { index ->
                val block = ShortArray(960) { pattern[(index * 960 + it) % pattern.size] }
                bare.encode(block, 0, 960, packet, 0, packet.size)
            }
        }

        val decoded: Decoded = decode(encode(input, pcm(48_000, 1)), 1)

        assertEquals(input.size, decoded.samples.size)
    }

    @Test
    fun `bit rate complexity and application reach the encoder`() {
        val expected: Map<OpusApplication, ConcentusApplication> = mapOf(
            OpusApplication.VOIP to ConcentusApplication.OPUS_APPLICATION_VOIP,
            OpusApplication.AUDIO to ConcentusApplication.OPUS_APPLICATION_AUDIO,
            OpusApplication.LOW_DELAY to ConcentusApplication.OPUS_APPLICATION_RESTRICTED_LOWDELAY,
        )
        for ((application, concentus) in expected) {
            val encoder = ConcentusEncoderPort.configured(Codec.Opus(24_000, application, 3), pcm(16_000, 1))

            assertEquals(concentus, encoder.application)
            assertEquals(24_000, encoder.bitrate)
            assertEquals(3, encoder.complexity)
        }
    }

    @Test
    fun `only the rates and channel counts of opus are offered`() {
        for (rate in rates) {
            assertEquals(Support.Supported, ConcentusEncoderPort.support(Codec.Opus(), pcm(rate, 2)))
        }
        for (rate in listOf(11025, 22050, 32000, 44100, 96000)) {
            assertEquals(
                refused(UnsupportedCode.COMBINATION_NOT_OFFERED),
                ConcentusEncoderPort.support(Codec.Opus(), pcm(rate, 1)),
            )
        }
        assertEquals(
            refused(UnsupportedCode.COMBINATION_NOT_OFFERED),
            ConcentusEncoderPort.support(Codec.Opus(), pcm(48_000, 3)),
        )
        assertEquals(
            refused(UnsupportedCode.PLATFORM_CANNOT),
            ConcentusEncoderPort.support(Codec.Aac(), pcm(48_000, 1)),
        )
        assertIs<EncoderResult.Failure>(
            ConcentusEncoderPort.open(Codec.Opus(), pcm(48_000, 1), EncoderTarget.Path("take.opus")),
        )
    }

    @Test
    fun `a file cut off in the middle keeps every whole page`() {
        val file: ByteArray = encode(sine(48_000, 1, 48_000 * 2 + 24_000), pcm(48_000, 1))
        val pages: List<OggPage> = oggPages(file)

        val cut: List<OggPage> = oggPages(file.copyOf(file.size - 10))

        assertEquals(pages.size - 1, cut.size)
        assertEquals(pages.dropLast(1).map { it.granule }, cut.map { it.granule })
        assertTrue(cut.all { it.crcStored == it.crcComputed })
        // One page a second of audio: at most a second is lost.
        assertEquals(96_000L, cut.last().granule)
    }

    @Test
    fun `a failed write is reported and every later call is safe`() {
        val files = FakeFileAccess()
        val file: FileWriter = writer(files)
        val encoder: AudioEncoder = open(file, pcm(48_000, 1))
        files.failNext(FakeOperation.Write, FileError.NoSpace(FILE), count = Int.MAX_VALUE)
        val second = FloatArray(48_000)
        val failure = EncoderResult.Failure(OutputError.File(FileError.NoSpace(FILE)))

        assertEquals(failure, encoder.encode(second + second, 0, 96_000))
        assertEquals(failure, encoder.encode(second, 0, 48_000))
        assertEquals(failure, encoder.finish())
        encoder.abandon()
        assertEquals(failure, encoder.finish())
    }

    @Test
    fun `a header that cannot be written is reported as a file error`() {
        val files = FakeFileAccess()
        val file: FileWriter = writer(files)
        files.failNext(FakeOperation.Write, FileError.NoSpace(FILE))

        val opened = ConcentusEncoderPort.open(Codec.Opus(), pcm(48_000, 1), EncoderTarget.Writer(file))

        assertEquals(OutputError.File(FileError.NoSpace(FILE)), assertIs<EncoderResult.Failure>(opened).error)
    }

    /** Concentus, except that the calls numbered in [failing] (from 1) assert as it does on clipped input. */
    private fun failingOn(failing: (Int) -> Boolean): PacketEncoder {
        var calls = 0
        return PacketEncoder { encoder, pcm, frames, packet ->
            if (failing(++calls)) throw AssertionError("celt_ilog2()")
            PacketEncoder.Concentus.encode(encoder, pcm, frames, packet)
        }
    }

    private fun open(files: FakeFileAccess, packetEncoder: PacketEncoder): ConcentusEncoder =
        assertIs<EncoderResult.Success<ConcentusEncoder>>(
            ConcentusEncoderPort.open(Codec.Opus(), pcm(48_000, 1), writer(files), packetEncoder),
        ).value

    /** Encodes [packets] packets of 20 ms of silence. */
    private fun ConcentusEncoder.packets(packets: Int): EncoderResult<Unit> =
        encode(FloatArray(960 * packets), 0, 960 * packets)

    @Test
    fun `the requested complexity returns a second after the first failure of the encoder`() {
        val encoder: ConcentusEncoder = open(FakeFileAccess(), failingOn { it == 1 })

        encoder.packets(1)
        assertEquals(0, encoder.complexity)
        encoder.packets(49)
        assertEquals(0, encoder.complexity)
        encoder.packets(1)

        assertEquals(10, encoder.complexity)
    }

    @Test
    fun `after a second failure the file stays at complexity 0`() {
        // Call 1 is the first packet and call 2 its retry; call 72 is the 71st packet.
        val encoder: ConcentusEncoder = open(FakeFileAccess(), failingOn { it == 1 || it == 72 })

        assertIs<EncoderResult.Success<Unit>>(encoder.packets(70))
        assertEquals(10, encoder.complexity)
        assertIs<EncoderResult.Success<Unit>>(encoder.packets(200))

        assertEquals(0, encoder.complexity)
    }

    @Test
    fun `an encoder that gives up leaves a properly ended file of what it encoded`() {
        val files = FakeFileAccess()
        val encoder: ConcentusEncoder = open(files, failingOn { it > 70 })
        val failure = EncoderResult.Failure(OutputError.Encoder("opus", platformCode = null))

        assertEquals(failure, encoder.packets(100))
        assertEquals(failure, encoder.finish())
        assertEquals(failure, encoder.finish())

        val pages: List<OggPage> = oggPages(read(files))
        assertEquals(4, pages.last().flags, "end of stream")
        assertEquals(70 * 960L, pages.last().granule)
        assertEquals(70 + 2, oggPackets(pages).size)
    }

    @Test
    fun `finishing twice changes nothing and a later encoder works`() {
        val files = FakeFileAccess()
        val first: FileWriter = writer(files)
        val encoder: AudioEncoder = open(first, pcm(16_000, 1))
        assertIs<EncoderResult.Success<Unit>>(encoder.encode(FloatArray(1600), 0, 1600))
        assertIs<EncoderResult.Success<Unit>>(encoder.finish())
        val written: ByteArray = read(files)

        assertIs<EncoderResult.Success<Unit>>(encoder.finish())
        assertIs<EncoderResult.Failure>(encoder.encode(FloatArray(1600), 0, 1600))
        encoder.abandon()

        assertContentEquals(written, read(files))
        first.close()
        assertTrue(encode(FloatArray(1600), pcm(16_000, 1)).isNotEmpty())
    }
}
