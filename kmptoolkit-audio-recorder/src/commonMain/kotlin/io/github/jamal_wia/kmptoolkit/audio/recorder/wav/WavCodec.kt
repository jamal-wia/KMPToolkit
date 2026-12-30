package io.github.jamal_wia.kmptoolkit.audio.recorder.wav

import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import kotlin.math.floor

/**
 * Pure, thread-safe PCM and RIFF/WAVE header encoding.
 *
 * One conversion rule for every integer format: scale by the integer range (32768 for 16 bit, 8388608 for 24 bit) in
 * `Double`, round to nearest with ties away from zero, clamp to the range; NaN becomes 0 and infinities clamp. A
 * `FLOAT32` value is kept and limited to [-1, 1], NaN becomes 0.
 *
 * The header is the canonical 44-byte one for 16-bit mono or stereo. Every other format uses `WAVE_FORMAT_EXTENSIBLE`
 * (68 bytes), and float adds a `fact` chunk (80 bytes).
 *
 * @since 8.0.0
 */
public object WavCodec {
    private const val MAX_RIFF_SIZE: Long = 0xFFFF_FFFEL
    private const val INT16_SCALE: Double = 32_768.0
    private const val INT24_SCALE: Double = 8_388_608.0

    /**
     * The largest data size for [format]: whole frames, small enough that the RIFF size is never the `0xFFFFFFFF`
     * sentinel.
     */
    public fun maxDataBytes(format: PcmFormat): Long {
        val block: Long = blockAlign(format).toLong()
        return (MAX_RIFF_SIZE - (headerBytes(format) - 8)) / block * block
    }

    /** 44, 68 (EXTENSIBLE integer PCM) or 80 (EXTENSIBLE float with a `fact` chunk). */
    public fun headerBytes(format: PcmFormat): Int = when {
        format.sampleFormat == SampleFormat.FLOAT32 -> 80
        format.sampleFormat == SampleFormat.INT16 && format.channelCount <= 2 -> 44
        else -> 68
    }

    /**
     * The header for [dataBytes] of audio in [format], with exact sizes. An odd [dataBytes] counts the pad byte that
     * the RIFF rules put after the data.
     *
     * @throws IllegalArgumentException when [dataBytes] is negative, above [maxDataBytes], or not whole frames.
     */
    public fun header(format: PcmFormat, dataBytes: Long): ByteArray {
        require(dataBytes in 0..maxDataBytes(format)) { "dataBytes out of range: $dataBytes" }
        require(dataBytes % blockAlign(format) == 0L) { "dataBytes must be whole frames, was $dataBytes" }
        val size: Int = headerBytes(format)
        val float: Boolean = format.sampleFormat == SampleFormat.FLOAT32
        val extensible: Boolean = size != 44
        val header = ByteArray(size)
        ascii(header, 0, "RIFF")
        le32(header, 4, riffSize(format, dataBytes))
        ascii(header, 8, "WAVE")
        ascii(header, 12, "fmt ")
        le32(header, 16, if (extensible) 40L else 16L)
        le16(header, 20, if (extensible) 0xFFFE else 1)
        le16(header, 22, format.channelCount)
        le32(header, 24, format.sampleRate.toLong())
        le32(header, 28, format.sampleRate.toLong() * blockAlign(format))
        le16(header, 32, blockAlign(format))
        le16(header, 34, bytesPerSample(format) * 8)
        if (extensible) {
            le16(header, 36, 22)
            le16(header, 38, bytesPerSample(format) * 8)
            le32(header, 40, CHANNEL_MASKS[format.channelCount - 1].toLong())
            // The sub-format GUID: the format tag followed by the fixed 14 bytes of KSDATAFORMAT_SUBTYPE_*.
            le16(header, 44, if (float) 3 else 1)
            GUID_TAIL.forEachIndexed { index, value -> header[46 + index] = value.toByte() }
        }
        if (float) {
            ascii(header, 60, "fact")
            le32(header, 64, 4L)
            le32(header, factOffset().toInt(), dataBytes / blockAlign(format))
        }
        ascii(header, size - 8, "data")
        le32(header, size - 4, dataBytes)
        return header
    }

    /**
     * Converts [length] samples of [samples] from [offset] to little-endian 16-bit integers in [destination] from
     * [destinationOffset] and returns the bytes written. Nothing outside that range of [destination] is touched.
     *
     * @throws IllegalArgumentException when a range does not fit its array.
     */
    public fun encodePcm16(
        samples: FloatArray,
        offset: Int = 0,
        length: Int = samples.size - offset,
        destination: ByteArray,
        destinationOffset: Int = 0,
    ): Int {
        requireRange(samples.size, offset, length, "samples")
        requireRange(destination.size, destinationOffset, length.toLong() * 2, "destination")
        for (index in 0 until length) {
            val value: Int = toInteger(samples[offset + index], INT16_SCALE)
            val at: Int = destinationOffset + index * 2
            destination[at] = value.toByte()
            destination[at + 1] = (value shr 8).toByte()
        }
        return length * 2
    }

    /** [encodePcm16] for packed little-endian 24-bit integers, three bytes per sample. */
    public fun encodePcm24(
        samples: FloatArray,
        offset: Int = 0,
        length: Int = samples.size - offset,
        destination: ByteArray,
        destinationOffset: Int = 0,
    ): Int {
        requireRange(samples.size, offset, length, "samples")
        requireRange(destination.size, destinationOffset, length.toLong() * 3, "destination")
        for (index in 0 until length) {
            val value: Int = toInteger(samples[offset + index], INT24_SCALE)
            val at: Int = destinationOffset + index * 3
            destination[at] = value.toByte()
            destination[at + 1] = (value shr 8).toByte()
            destination[at + 2] = (value shr 16).toByte()
        }
        return length * 3
    }

    /**
     * Converts [sampleCount] little-endian 16-bit integers of [source] from [sourceOffset] to floats `s / 32768`, the
     * exact inverse of [encodePcm16].
     *
     * @throws IllegalArgumentException when a range does not fit its array.
     */
    public fun decodePcm16ToFloat(
        source: ByteArray,
        sourceOffset: Int,
        sampleCount: Int,
        destination: FloatArray,
        destinationOffset: Int = 0,
    ) {
        requireRange(destination.size, destinationOffset, sampleCount, "destination")
        requireRange(source.size, sourceOffset, sampleCount.toLong() * 2, "source")
        for (index in 0 until sampleCount) {
            val at: Int = sourceOffset + index * 2
            val value: Int = (source[at].toInt() and 0xFF) or (source[at + 1].toInt() shl 8)
            destination[destinationOffset + index] = value / 32_768f
        }
    }

    /**
     * Replaces [length] samples from [offset] with the exact values [format] can hold, so that every output of one
     * recording carries the same values.
     *
     * @throws IllegalArgumentException when the range does not fit [samples].
     */
    public fun quantize(samples: FloatArray, offset: Int, length: Int, format: SampleFormat) {
        requireRange(samples.size, offset, length, "samples")
        val scale: Double = when (format) {
            SampleFormat.INT16 -> INT16_SCALE
            SampleFormat.INT24 -> INT24_SCALE
            SampleFormat.FLOAT32 -> 0.0
        }
        for (index in offset until offset + length) {
            val sample: Float = samples[index]
            samples[index] = when {
                sample.isNaN() -> 0f
                scale == 0.0 -> sample.coerceIn(-1f, 1f)
                else -> (toInteger(sample, scale) / scale).toFloat()
            }
        }
    }

    internal fun bytesPerSample(format: PcmFormat): Int = when (format.sampleFormat) {
        SampleFormat.INT16 -> 2
        SampleFormat.INT24 -> 3
        SampleFormat.FLOAT32 -> 4
    }

    internal fun blockAlign(format: PcmFormat): Int = bytesPerSample(format) * format.channelCount

    /** The value of the RIFF size field: everything after it, the pad byte of odd data included. */
    internal fun riffSize(format: PcmFormat, dataBytes: Long): Long =
        headerBytes(format) - 8 + dataBytes + (dataBytes and 1L)

    /** Where the frame count of the `fact` chunk of a float file is. */
    internal fun factOffset(): Long = 68L

    /** The integer a sample becomes at [scale], by the one conversion rule. */
    internal fun toInteger(sample: Float, scale: Double): Int {
        if (sample.isNaN()) return 0
        val scaled: Double = (sample.toDouble() * scale).coerceIn(-scale, scale - 1)
        val rounded: Double = if (scaled >= 0) floor(scaled + 0.5) else -floor(-scaled + 0.5)
        return rounded.toInt()
    }

    private fun requireRange(size: Int, offset: Int, length: Int, name: String) {
        requireRange(size, offset, length.toLong(), name)
        require(length >= 0) { "$name length must not be negative, was $length" }
    }

    private fun requireRange(size: Int, offset: Int, length: Long, name: String) {
        require(offset >= 0 && length >= 0 && offset + length <= size) {
            "$name range offset=$offset length=$length does not fit size $size"
        }
    }

    private val CHANNEL_MASKS: IntArray = intArrayOf(0x4, 0x3, 0x7, 0x33, 0x37, 0x3F, 0x13F, 0x63F)
    private val GUID_TAIL: IntArray =
        intArrayOf(0x00, 0x00, 0x00, 0x00, 0x10, 0x00, 0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71)

    private fun ascii(target: ByteArray, at: Int, text: String) {
        text.forEachIndexed { index, char -> target[at + index] = char.code.toByte() }
    }

    private fun le16(target: ByteArray, at: Int, value: Int) {
        target[at] = value.toByte()
        target[at + 1] = (value shr 8).toByte()
    }

    private fun le32(target: ByteArray, at: Int, value: Long) {
        for (byte in 0 until 4) target[at + byte] = (value shr (8 * byte)).toByte()
    }
}
