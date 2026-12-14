package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac

/** Most significant bit first, as FLAC writes everything. */
internal class BitWriter(initialCapacity: Int = 1 shl 14) {
    var bytes: ByteArray = ByteArray(initialCapacity)
        private set
    var size: Int = 0
        private set
    private var pending: Long = 0
    private var pendingBits: Int = 0

    fun reset() {
        size = 0
        pending = 0
        pendingBits = 0
    }

    /** The low [bits] bits of [value], at most 32. */
    fun write(value: Long, bits: Int) {
        if (bits == 0) return
        pending = (pending shl bits) or (value and ((1L shl bits) - 1))
        pendingBits += bits
        while (pendingBits >= 8) {
            pendingBits -= 8
            put((pending shr pendingBits).toByte())
        }
    }

    /** [zeros] zero bits followed by a one. */
    fun writeUnary(zeros: Long) {
        var left: Long = zeros
        while (left >= 32) {
            write(0L, 32)
            left -= 32
        }
        write(1L, left.toInt() + 1)
    }

    /** Pads with zeros to a whole byte. */
    fun align() {
        if (pendingBits > 0) write(0L, 8 - pendingBits)
    }

    private fun put(byte: Byte) {
        if (size == bytes.size) bytes = bytes.copyOf(bytes.size * 2)
        bytes[size++] = byte
    }
}
