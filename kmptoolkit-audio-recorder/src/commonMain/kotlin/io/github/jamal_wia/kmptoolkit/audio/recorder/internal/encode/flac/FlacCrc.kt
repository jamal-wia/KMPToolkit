package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac

/** CRC-8 of a FLAC frame header: polynomial 0x07, initial value 0. */
internal fun flacCrc8(bytes: ByteArray, length: Int): Int {
    var crc = 0
    for (i in 0 until length) {
        crc = crc xor (bytes[i].toInt() and 0xFF)
        repeat(8) { crc = if (crc and 0x80 != 0) ((crc shl 1) xor 0x07) and 0xFF else (crc shl 1) and 0xFF }
    }
    return crc
}

private val CRC16_TABLE: IntArray = IntArray(256) { index ->
    var crc: Int = index shl 8
    repeat(8) { crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x8005) and 0xFFFF else (crc shl 1) and 0xFFFF }
    crc
}

/** CRC-16 of a whole FLAC frame: polynomial 0x8005, initial value 0. */
internal fun flacCrc16(bytes: ByteArray, length: Int): Int {
    var crc = 0
    for (i in 0 until length) {
        crc = ((crc shl 8) and 0xFFFF) xor CRC16_TABLE[(crc shr 8) xor (bytes[i].toInt() and 0xFF)]
    }
    return crc
}
