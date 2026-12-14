package io.github.jamal_wia.kmptoolkit.audio.recorder.formats

import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac.flacCrc16
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac.flacCrc8
import kotlin.test.assertEquals

/** What a decode of a whole file found. */
internal class Decoded(
    val sampleRate: Int,
    val bitsPerSample: Int,
    val totalFrames: Long,
    val md5: ByteArray,
    /** Interleaved. */
    val samples: IntArray,
    /** Subframe types seen: 0 constant, 1 verbatim, 8..12 fixed, 32.. LPC. */
    val types: Set<Int>,
)

private class Bits(val bytes: ByteArray, var position: Int) {
    private var bit: Int = 0

    fun read(count: Int): Long {
        var value = 0L
        repeat(count) {
            value = (value shl 1) or ((bytes[position].toInt() shr (7 - bit)) and 1).toLong()
            if (++bit == 8) {
                bit = 0
                position++
            }
        }
        return value
    }

    fun signed(count: Int): Int = ((read(count) shl (64 - count)) shr (64 - count)).toInt()

    fun unary(): Long {
        var zeros = 0L
        while (read(1) == 0L) zeros++
        return zeros
    }

    fun align() {
        if (bit != 0) {
            bit = 0
            position++
        }
    }
}

/** A minimal decoder of the FLAC subset this library writes, written from the format description. Test only. */
internal fun decodeFlac(file: ByteArray): Decoded {
    assertEquals("fLaC", file.decodeToString(0, 4))
    val info = Bits(file, 8)
    info.read(16)
    info.read(16)
    info.read(24)
    info.read(24)
    val rate: Int = info.read(20).toInt()
    val channels: Int = info.read(3).toInt() + 1
    val bps: Int = info.read(5).toInt() + 1
    val total: Long = info.read(36)
    val md5: ByteArray = file.copyOfRange(info.position, info.position + 16)
    val samples = mutableListOf<Int>()
    val types = mutableSetOf<Int>()
    var at = 42
    var frame = 0L
    while (at < file.size) {
        val bits = Bits(file, at)
        assertEquals(0x3FFEL, bits.read(14))
        bits.read(2)
        val sizeCode: Int = bits.read(4).toInt()
        val rateCode: Int = bits.read(4).toInt()
        assertEquals((channels - 1).toLong(), bits.read(4))
        assertEquals(if (bps == 16) 4L else 6L, bits.read(3))
        bits.read(1)
        var number: Long = bits.read(8)
        if (number >= 0x80) {
            var extra = 0
            while (number and (0x40L shr extra) != 0L) extra++
            number = number and (0x3FL shr extra)
            repeat(extra) { number = (number shl 6) or (bits.read(8) and 0x3F) }
        }
        assertEquals(frame++, number)
        val count: Int = when (sizeCode) {
            0x6 -> bits.read(8).toInt() + 1
            0x7 -> bits.read(16).toInt() + 1
            else -> 256 shl (sizeCode - 8)
        }
        val stated: Int = when (rateCode) {
            0xC -> bits.read(8).toInt() * 1_000
            0xD -> bits.read(16).toInt()
            0xE -> bits.read(16).toInt() * 10
            0 -> rate
            else -> intArrayOf(
                88_200, 176_400, 192_000, 8_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000, 96_000,
            )[rateCode - 1]
        }
        assertEquals(rate, stated)
        val headerEnd: Int = bits.position
        assertEquals(flacCrc8(file.copyOfRange(at, headerEnd), headerEnd - at).toLong(), bits.read(8))
        val block: Array<IntArray> = Array(channels) { subframe(bits, count, bps, types) }
        bits.align()
        val end: Int = bits.position
        assertEquals(flacCrc16(file.copyOfRange(at, end), end - at).toLong(), bits.read(16))
        for (i in 0 until count) for (channel in 0 until channels) samples += block[channel][i]
        at = bits.position
    }
    return Decoded(rate, bps, total, md5, samples.toIntArray(), types)
}

private fun subframe(bits: Bits, count: Int, bps: Int, types: MutableSet<Int>): IntArray {
    assertEquals(0L, bits.read(1))
    val type: Int = bits.read(6).toInt()
    assertEquals(0L, bits.read(1))
    types += type
    val out = IntArray(count)
    if (type == 0) {
        out.fill(bits.signed(bps))
        return out
    }
    if (type == 1) {
        for (i in 0 until count) out[i] = bits.signed(bps)
        return out
    }
    val lpc: Boolean = type >= 32
    val order: Int = if (lpc) type - 31 else type - 8
    for (i in 0 until order) out[i] = bits.signed(bps)
    var shift = 0
    var coefficients = IntArray(0)
    if (lpc) {
        val precision: Int = bits.read(4).toInt() + 1
        shift = bits.signed(5)
        coefficients = IntArray(order) { bits.signed(precision) }
    }
    val method: Long = bits.read(2)
    val partitions: Int = 1 shl bits.read(4).toInt()
    var i: Int = order
    for (partition in 0 until partitions) {
        val parameter: Int = bits.read(if (method == 0L) 4 else 5).toInt()
        while (i < (partition + 1) * (count / partitions)) {
            val folded: Long = (bits.unary() shl parameter) or bits.read(parameter)
            val residual: Long = (folded shr 1) xor -(folded and 1)
            val prediction: Long = if (lpc) {
                var sum = 0L
                for (j in 0 until order) sum += coefficients[j].toLong() * out[i - 1 - j]
                sum shr shift
            } else {
                when (order) {
                    0 -> 0L
                    1 -> out[i - 1].toLong()
                    2 -> 2L * out[i - 1] - out[i - 2]
                    3 -> 3L * out[i - 1] - 3L * out[i - 2] + out[i - 3]
                    else -> 4L * out[i - 1] - 6L * out[i - 2] + 4L * out[i - 3] - out[i - 4]
                }
            }
            out[i++] = (residual + prediction).toInt()
        }
    }
    return out
}
