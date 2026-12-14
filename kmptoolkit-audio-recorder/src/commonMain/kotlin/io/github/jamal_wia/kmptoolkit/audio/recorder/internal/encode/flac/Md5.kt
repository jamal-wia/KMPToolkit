package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac

/** RFC 1321 MD5, streaming. FLAC stores it as the fingerprint of the unencoded audio; it is not used for security. */
internal class Md5 {
    private val state: IntArray = intArrayOf(0x67452301, 0xEFCDAB89.toInt(), 0x98BADCFE.toInt(), 0x10325476)
    private val block: ByteArray = ByteArray(64)
    private val words: IntArray = IntArray(16)
    private var length: Long = 0

    fun update(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset) {
        var from: Int = offset
        val end: Int = offset + count
        var filled: Int = (length % 64).toInt()
        length += count
        while (from < end) {
            val step: Int = minOf(64 - filled, end - from)
            bytes.copyInto(block, filled, from, from + step)
            filled += step
            from += step
            if (filled == 64) {
                transform(state, block)
                filled = 0
            }
        }
    }

    /** The 16-byte digest of everything given so far; the instance can go on being updated. */
    fun digest(): ByteArray {
        val tail: Int = (length % 64).toInt()
        val padded = ByteArray(if (tail < 56) 64 else 128)
        block.copyInto(padded, 0, 0, tail)
        padded[tail] = 0x80.toByte()
        val bits: Long = length * 8
        for (byte in 0 until 8) padded[padded.size - 8 + byte] = (bits shr (8 * byte)).toByte()
        val result: IntArray = state.copyOf()
        var at = 0
        while (at < padded.size) {
            transform(result, padded.copyOfRange(at, at + 64))
            at += 64
        }
        return ByteArray(16) { (result[it / 4] shr (8 * (it % 4))).toByte() }
    }

    private fun transform(target: IntArray, input: ByteArray) {
        for (i in 0 until 16) {
            var word = 0
            for (byte in 0 until 4) word = word or ((input[i * 4 + byte].toInt() and 0xFF) shl (8 * byte))
            words[i] = word
        }
        var a: Int = target[0]
        var b: Int = target[1]
        var c: Int = target[2]
        var d: Int = target[3]
        for (i in 0 until 64) {
            val f: Int
            val g: Int
            when (i / 16) {
                0 -> {
                    f = (b and c) or (b.inv() and d)
                    g = i
                }
                1 -> {
                    f = (d and b) or (d.inv() and c)
                    g = (5 * i + 1) % 16
                }
                2 -> {
                    f = b xor c xor d
                    g = (3 * i + 5) % 16
                }
                else -> {
                    f = c xor (b or d.inv())
                    g = (7 * i) % 16
                }
            }
            val rotated: Int = (a + f + CONSTANTS[i] + words[g]).rotateLeft(SHIFTS[(i / 16) * 4 + i % 4])
            a = d
            d = c
            c = b
            b += rotated
        }
        target[0] += a
        target[1] += b
        target[2] += c
        target[3] += d
    }

    private companion object {
        val SHIFTS: IntArray = intArrayOf(7, 12, 17, 22, 5, 9, 14, 20, 4, 11, 16, 23, 6, 10, 15, 21)

        // floor(abs(sin(i + 1)) * 2^32), written out so that no platform maths library is involved.
        val CONSTANTS: IntArray = longArrayOf(
            0xd76aa478, 0xe8c7b756, 0x242070db, 0xc1bdceee, 0xf57c0faf, 0x4787c62a, 0xa8304613, 0xfd469501,
            0x698098d8, 0x8b44f7af, 0xffff5bb1, 0x895cd7be, 0x6b901122, 0xfd987193, 0xa679438e, 0x49b40821,
            0xf61e2562, 0xc040b340, 0x265e5a51, 0xe9b6c7aa, 0xd62f105d, 0x02441453, 0xd8a1e681, 0xe7d3fbc8,
            0x21e1cde6, 0xc33707d6, 0xf4d50d87, 0x455a14ed, 0xa9e3e905, 0xfcefa3f8, 0x676f02d9, 0x8d2a4c8a,
            0xfffa3942, 0x8771f681, 0x6d9d6122, 0xfde5380c, 0xa4beea44, 0x4bdecfa9, 0xf6bb4b60, 0xbebfbc70,
            0x289b7ec6, 0xeaa127fa, 0xd4ef3085, 0x04881d05, 0xd9d4d039, 0xe6db99e5, 0x1fa27cf8, 0xc4ac5665,
            0xf4292244, 0x432aff97, 0xab9423a7, 0xfc93a039, 0x655b59c3, 0x8f0ccc92, 0xffeff47d, 0x85845dd1,
            0x6fa87e4f, 0xfe2ce6e0, 0xa3014314, 0x4e0811a1, 0xf7537e82, 0xbd3af235, 0x2ad7d2bb, 0xeb86d391,
        ).let { values -> IntArray(values.size) { values[it].toInt() } }
    }
}
