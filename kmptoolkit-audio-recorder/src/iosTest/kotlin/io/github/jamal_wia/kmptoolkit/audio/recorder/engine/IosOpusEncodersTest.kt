@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.getOrNull
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import platform.AVFAudio.AVAudioCompressedBuffer
import platform.AVFAudio.AVAudioConverter
import platform.AVFAudio.AVAudioConverterInputStatus_EndOfStream
import platform.AVFAudio.AVAudioConverterInputStatus_HaveData
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatFloat32
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.kAudioFormatOpus
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What an Ogg file holds: its packets and the position of its last page. */
private class Ogg(val packets: List<ByteArray>, val lastGranule: Long, val lastIsMarked: Boolean)

private fun parse(bytes: ByteArray): Ogg {
    val packets: MutableList<ByteArray> = mutableListOf()
    var pending = ByteArray(0)
    var at = 0
    var granule = 0L
    var type = 0
    while (at < bytes.size) {
        assertEquals("OggS", bytes.decodeToString(at, at + 4))
        type = bytes[at + 5].toInt()
        granule = 0L
        for (byte in 7 downTo 0) granule = (granule shl 8) or (bytes[at + 6 + byte].toLong() and 0xFF)
        val segments: Int = bytes[at + 26].toInt() and 0xFF
        var body: Int = at + 27 + segments
        for (index in 0 until segments) {
            val size: Int = bytes[at + 27 + index].toInt() and 0xFF
            pending += bytes.copyOfRange(body, body + size)
            body += size
            if (size < 255) {
                packets += pending
                pending = ByteArray(0)
            }
        }
        at = body
    }
    return Ogg(packets, granule, type and 4 != 0)
}

/** Decodes raw Opus packets to 48 kHz mono with the system decoder. */
private fun decode(packets: List<ByteArray>): FloatArray {
    val from: AVAudioFormat = memScoped {
        val description: AudioStreamBasicDescription = alloc<AudioStreamBasicDescription>().apply {
            mSampleRate = 48_000.0
            mFormatID = kAudioFormatOpus
            mFormatFlags = 0u
            mBytesPerPacket = 0u
            mFramesPerPacket = 960u
            mBytesPerFrame = 0u
            mChannelsPerFrame = 1u
            mBitsPerChannel = 0u
            mReserved = 0u
        }
        AVAudioFormat(streamDescription = description.ptr)
    }
    val to = AVAudioFormat(
        commonFormat = AVAudioPCMFormatFloat32,
        sampleRate = 48_000.0,
        channels = 1u,
        interleaved = false,
    )
    val converter = AVAudioConverter(fromFormat = from, toFormat = to)
    val result: MutableList<Float> = mutableListOf()
    var next = 0
    var ended = false
    while (!ended) {
        val output = AVAudioPCMBuffer(pCMFormat = to, frameCapacity = 4_800u)
        converter.convertToBuffer(output, error = null) { _, state ->
            if (next >= packets.size) {
                state!!.pointed.value = AVAudioConverterInputStatus_EndOfStream
                null
            } else {
                val packet: ByteArray = packets[next++]
                val input = AVAudioCompressedBuffer(
                    format = from,
                    packetCapacity = 1u,
                    maximumPacketSize = packet.size.toLong(),
                )
                val data = input.data!!.reinterpret<ByteVar>()
                for (index in packet.indices) data[index] = packet[index]
                input.byteLength = packet.size.toUInt()
                input.packetCount = 1u
                input.packetDescriptions!![0].mStartOffset = 0
                input.packetDescriptions!![0].mDataByteSize = packet.size.toUInt()
                input.packetDescriptions!![0].mVariableFramesInPacket = 0u
                state!!.pointed.value = AVAudioConverterInputStatus_HaveData
                input
            }
        }
        val channel: kotlinx.cinterop.CPointer<FloatVar> = output.floatChannelData!![0]!!
        for (frame in 0 until output.frameLength.toInt()) result += channel[frame]
        ended = output.frameLength == 0u
    }
    return result.toFloatArray()
}

class IosOpusEncodersTest {

    private val files = FakeFileAccess()
    private val path = "/a.ogg"

    private fun sine(rate: Int, frames: Int): FloatArray =
        FloatArray(frames) { (sin(2 * PI * 440 * it / rate) * 0.5).toFloat() }

    private fun encode(rate: Int, frames: Int): Pair<Ogg, Int> {
        val writer = assertNotNull(files.createWriter(path).getOrNull())
        val encoder = assertIs<IosOpusEncoders.Encoder>(
            assertIs<EncoderResult.Success<AudioEncoder>>(
                IosOpusEncoders.open(Codec.Opus(), PcmFormat(rate, 1, SampleFormat.FLOAT32), EncoderTarget.Writer(writer)),
            ).value,
        )
        val samples: FloatArray = sine(rate, frames)
        var at = 0
        while (at < frames) {
            val step: Int = minOf(1_000, frames - at)
            assertIs<EncoderResult.Success<Unit>>(encoder.encode(samples, at, step))
            at += step
        }
        assertIs<EncoderResult.Success<Unit>>(encoder.finish())
        assertIs<EncoderResult.Failure>(encoder.encode(samples, 0, 1))
        writer.close()
        return parse(assertNotNull(files.readBytes(path, 1L shl 20).getOrNull())) to encoder.preSkip
    }

    @Test
    fun oneSecondAt16k_isAnOggOpusStreamThatDecodesToTheTone() {
        val (ogg, preSkip) = encode(16_000, 16_000)

        assertTrue(preSkip in 1..3_840, "pre-skip $preSkip")
        assertEquals("OpusHead", ogg.packets[0].decodeToString(0, 8))
        assertEquals("OpusTags", ogg.packets[1].decodeToString(0, 8))
        assertEquals(preSkip, (ogg.packets[0][10].toInt() and 0xFF) or ((ogg.packets[0][11].toInt() and 0xFF) shl 8))
        assertTrue(ogg.lastIsMarked)
        assertEquals(preSkip + 48_000L, ogg.lastGranule)

        val audio: List<ByteArray> = ogg.packets.drop(2)
        assertTrue(audio.size * 960L >= ogg.lastGranule, "${audio.size} packets for ${ogg.lastGranule}")
        val decoded: FloatArray = decode(audio)
        assertTrue(decoded.size >= 48_000, "decoded ${decoded.size}")
        // Away from the edges a half-scale sine has an RMS of 0.354 and 880 zero crossings a second.
        val middle: FloatArray = decoded.copyOfRange(12_000, 36_000)
        val rms: Float = sqrt(middle.map { it * it }.sum() / middle.size)
        assertTrue(rms in 0.3f..0.4f, "rms $rms")
        val crossings: Int = (1 until middle.size).count { (middle[it - 1] < 0) != (middle[it] < 0) }
        assertTrue(crossings in 420..460, "crossings $crossings")
    }

    @Test
    fun aLengthThatIsNoWholePacket_endsWhereTheAudioDoes() {
        val (ogg, preSkip) = encode(48_000, 5_003)

        assertEquals(preSkip + 5_003L, ogg.lastGranule)
        assertTrue((ogg.packets.size - 2) * 960L >= ogg.lastGranule)
    }

    @Test
    fun everyRateChannelCountAndEndOfTheBitRates_encodesAWholeStream() {
        for (rate in listOf(8000, 12000, 16000, 24000, 48000)) {
            for (channels in 1..2) {
                for (bitRate in listOf(6_000, 510_000)) {
                    val file = "/$rate-$channels-$bitRate.ogg"
                    val writer = assertNotNull(files.createWriter(file).getOrNull())
                    val format = PcmFormat(rate, channels, SampleFormat.FLOAT32)
                    val encoder = assertIs<IosOpusEncoders.Encoder>(
                        assertIs<EncoderResult.Success<AudioEncoder>>(
                            IosOpusEncoders.open(Codec.Opus(bitRate), format, EncoderTarget.Writer(writer)),
                        ).value,
                    )
                    val tenth: Int = rate / 10
                    assertIs<EncoderResult.Success<Unit>>(encoder.encode(FloatArray(tenth * channels) { 0.25f }, 0, tenth))
                    assertIs<EncoderResult.Success<Unit>>(encoder.finish(), file)
                    val ogg: Ogg = parse(assertNotNull(files.readBytes(file, 1L shl 20).getOrNull()))
                    assertEquals(channels, ogg.packets[0][9].toInt(), file)
                    assertEquals(encoder.preSkip + 4_800L, ogg.lastGranule, file)
                    assertTrue((ogg.packets.size - 2) * 960L >= ogg.lastGranule, file)
                }
            }
        }
    }

    @Test
    fun onlyOpusAtItsOwnRates_isSupported() {
        val format = PcmFormat(48_000, 2, SampleFormat.FLOAT32)
        assertEquals(Support.Supported, IosOpusEncoders.support(Codec.Opus(), format))
        assertEquals(Support.Supported, IosSystemEncoders.support(Codec.Opus(), format))
        val refused: Support = IosOpusEncoders.support(Codec.Opus(), PcmFormat(44_100, 1, SampleFormat.FLOAT32))
        assertEquals(UnsupportedCode.COMBINATION_NOT_OFFERED, assertIs<Support.No>(refused).reason.code)
    }
}
