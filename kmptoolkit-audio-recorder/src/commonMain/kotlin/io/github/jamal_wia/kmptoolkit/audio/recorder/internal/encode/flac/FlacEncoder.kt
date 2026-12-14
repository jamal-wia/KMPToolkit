@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac

import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioEncoder
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavCodec
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.FileWriter

internal const val FLAC_BLOCK_FRAMES: Int = 4096

/**
 * A FLAC stream written frame by frame into [writer], which it does not close. 16-bit input is encoded at 16 bits,
 * 24-bit and float input at 24 bits. A file cut off before [finish] keeps every whole frame and says "length unknown".
 */
internal class FlacEncoder private constructor(
    private val writer: FileWriter,
    private val format: PcmFormat,
    compressionLevel: Int,
) : AudioEncoder {
    private val channels: Int = format.channelCount
    private val bitsPerSample: Int = if (format.sampleFormat == SampleFormat.INT16) 16 else 24
    private val scale: Double = if (bitsPerSample == 16) 32_768.0 else 8_388_608.0
    private val effort: FlacEffort = FlacEffort(compressionLevel)
    private val block: Array<IntArray> = Array(channels) { IntArray(FLAC_BLOCK_FRAMES) }
    private var filled: Int = 0
    private val out: BitWriter = BitWriter()
    private val md5: Md5 = Md5()
    private val pcm: ByteArray = ByteArray(FLAC_BLOCK_FRAMES * channels * (bitsPerSample / 8))
    private var frameNumber: Long = 0
    private var totalFrames: Long = 0
    private var minFrameBytes: Int = 0
    private var maxFrameBytes: Int = 0
    private var failure: OutputError? = null
    private var closed: Boolean = false

    override fun encode(samples: FloatArray, offset: Int, frames: Int): EncoderResult<Unit> {
        failure?.let { return EncoderResult.Failure(it) }
        check(!closed) { "the encoder is closed" }
        var from = 0
        while (from < frames) {
            val step: Int = minOf(FLAC_BLOCK_FRAMES - filled, frames - from)
            for (channel in 0 until channels) {
                val target: IntArray = block[channel]
                var at: Int = offset + from * channels + channel
                for (i in filled until filled + step) {
                    target[i] = WavCodec.toInteger(samples[at], scale)
                    at += channels
                }
            }
            filled += step
            from += step
            if (filled == FLAC_BLOCK_FRAMES) writeFrame()?.let { return EncoderResult.Failure(it) }
        }
        return EncoderResult.Success(Unit)
    }

    /** Writes the last partial block and patches STREAMINFO; after a failed write it patches what was written. */
    override fun finish(): EncoderResult<Unit> {
        if (closed) return failure?.let { EncoderResult.Failure(it) } ?: EncoderResult.Success(Unit)
        if (failure == null && filled > 0) writeFrame()
        closed = true
        val patched: FileResult<Unit> = writer.writeAt(8L, streamInfo())
        val error: OutputError? = failure ?: (patched as? FileResult.Failure)?.let { OutputError.File(it.error) }
        return if (error == null) EncoderResult.Success(Unit) else EncoderResult.Failure(error)
    }

    override fun abandon() {
        closed = true
    }

    private fun writeFrame(): OutputError? {
        val count: Int = filled
        out.reset()
        writeHeader(count)
        for (channel in 0 until channels) writeSubframe(out, block[channel], count, bitsPerSample, effort)
        out.align()
        out.write(flacCrc16(out.bytes, out.size).toLong(), 16)
        val written: FileResult<Long> = writer.append(out.bytes, 0, out.size)
        if (written is FileResult.Failure) {
            val error = OutputError.File(written.error)
            failure = error
            return error
        }
        val bytes: Int = out.size
        minFrameBytes = if (minFrameBytes == 0) bytes else minOf(minFrameBytes, bytes)
        maxFrameBytes = maxOf(maxFrameBytes, bytes)
        fingerprint(count)
        totalFrames += count
        frameNumber++
        filled = 0
        return null
    }

    private fun writeHeader(count: Int) {
        out.write(0x3FFEL, 14)
        out.write(0L, 2)
        val sizeCode: Int = when {
            count == FLAC_BLOCK_FRAMES -> 0xC
            count <= 256 -> 0x6
            else -> 0x7
        }
        out.write(sizeCode.toLong(), 4)
        val rateCode: Int = rateCode(format.sampleRate)
        out.write(rateCode.toLong(), 4)
        out.write((channels - 1).toLong(), 4)
        out.write(if (bitsPerSample == 16) 4L else 6L, 3)
        out.write(0L, 1)
        writeCodedNumber(frameNumber)
        if (sizeCode == 0x6) out.write((count - 1).toLong(), 8)
        if (sizeCode == 0x7) out.write((count - 1).toLong(), 16)
        when (rateCode) {
            RATE_IN_KHZ -> out.write((format.sampleRate / 1_000).toLong(), 8)
            RATE_IN_HZ -> out.write(format.sampleRate.toLong(), 16)
            RATE_IN_TENS_OF_HZ -> out.write((format.sampleRate / 10).toLong(), 16)
        }
        out.write(flacCrc8(out.bytes, out.size).toLong(), 8)
    }

    /**
     * A rate without a code of its own follows the block size. Code 0, "see STREAMINFO", leaves the streamable subset
     * and is left for rates no frame header can say.
     */
    private fun rateCode(rate: Int): Int {
        val listed: Int = RATE_CODES.indexOf(rate)
        return when {
            listed >= 0 -> listed + 1
            rate % 1_000 == 0 && rate / 1_000 <= 0xFF -> RATE_IN_KHZ
            rate <= 0xFFFF -> RATE_IN_HZ
            rate % 10 == 0 && rate / 10 <= 0xFFFF -> RATE_IN_TENS_OF_HZ
            else -> 0
        }
    }

    /** The frame number in the UTF-8-like coding of the format. */
    private fun writeCodedNumber(value: Long) {
        if (value < 0x80) {
            out.write(value, 8)
            return
        }
        var extra = 1
        while (value >= 1L shl (5 * extra + 6)) extra++
        val lead: Long = (0xFFL shl (7 - extra)) and 0xFF
        out.write(lead or (value shr (6 * extra)), 8)
        for (i in extra - 1 downTo 0) out.write(0x80L or ((value shr (6 * i)) and 0x3F), 8)
    }

    private fun fingerprint(count: Int) {
        val width: Int = bitsPerSample / 8
        var at = 0
        for (i in 0 until count) {
            for (channel in 0 until channels) {
                val value: Int = block[channel][i]
                for (byte in 0 until width) pcm[at++] = (value shr (8 * byte)).toByte()
            }
        }
        md5.update(pcm, 0, at)
    }

    /** The 34 bytes of the STREAMINFO block. */
    private fun streamInfo(): ByteArray {
        val info = BitWriter(64)
        info.write(FLAC_BLOCK_FRAMES.toLong(), 16)
        info.write(FLAC_BLOCK_FRAMES.toLong(), 16)
        info.write(minFrameBytes.toLong(), 24)
        info.write(maxFrameBytes.toLong(), 24)
        info.write(format.sampleRate.toLong(), 20)
        info.write((channels - 1).toLong(), 3)
        info.write((bitsPerSample - 1).toLong(), 5)
        // 36 bits; 0 means unknown, which is also what a longer stream has to say.
        val total: Long = if (totalFrames < 1L shl 36) totalFrames else 0L
        info.write(total shr 32, 4)
        info.write(total, 32)
        val digest: ByteArray = if (totalFrames == 0L) ByteArray(16) else md5.digest()
        for (byte in digest) info.write(byte.toLong(), 8)
        return info.bytes.copyOf(info.size)
    }

    internal companion object {
        /** Frame header codes 1..11. */
        private val RATE_CODES: IntArray =
            intArrayOf(88_200, 176_400, 192_000, 8_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000, 96_000)

        private const val RATE_IN_KHZ: Int = 0xC
        private const val RATE_IN_HZ: Int = 0xD
        private const val RATE_IN_TENS_OF_HZ: Int = 0xE

        /** Writes the stream marker and a first STREAMINFO to [writer]. */
        fun open(writer: FileWriter, format: PcmFormat, compressionLevel: Int): EncoderResult<FlacEncoder> {
            val encoder = FlacEncoder(writer, format, compressionLevel)
            val head: ByteArray = byteArrayOf(0x66, 0x4C, 0x61, 0x43, 0x80.toByte(), 0, 0, 34) + encoder.streamInfo()
            val written: FileResult<Long> = writer.append(head)
            return if (written is FileResult.Failure) {
                EncoderResult.Failure(OutputError.File(written.error))
            } else {
                EncoderResult.Success(encoder)
            }
        }
    }
}
