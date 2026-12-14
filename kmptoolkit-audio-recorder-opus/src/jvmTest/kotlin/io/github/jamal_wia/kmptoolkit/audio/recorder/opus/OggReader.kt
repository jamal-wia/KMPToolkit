package io.github.jamal_wia.kmptoolkit.audio.recorder.opus

/** One page of an Ogg stream as read back by the test. */
internal class OggPage(
    val flags: Int,
    val granule: Long,
    val sequence: Int,
    val crcStored: Int,
    val crcComputed: Int,
    /** Segments of this page, in order; a segment shorter than 255 ends a packet. */
    val segments: List<ByteArray>,
)

/** The whole pages of [bytes]; a cut-off last page is left out. */
internal fun oggPages(bytes: ByteArray): List<OggPage> {
    val pages: MutableList<OggPage> = mutableListOf()
    var at = 0
    while (at + 27 <= bytes.size) {
        check(String(bytes, at, 4, Charsets.US_ASCII) == "OggS") { "no capture pattern at $at" }
        val count: Int = bytes[at + 26].toInt() and 0xFF
        if (at + 27 + count > bytes.size) break
        val sizes: List<Int> = List(count) { bytes[at + 27 + it].toInt() and 0xFF }
        val length: Int = 27 + count + sizes.sum()
        if (at + length > bytes.size) break
        val page: ByteArray = bytes.copyOfRange(at, at + length)
        var body = 27 + count
        val segments: List<ByteArray> = sizes.map { size -> page.copyOfRange(body, body + size).also { body += size } }
        val stored: Int = little(page, 22, 4).toInt()
        page.fill(0, 22, 26)
        pages += OggPage(
            flags = page[5].toInt(),
            granule = little(page, 6, 8),
            sequence = little(page, 18, 4).toInt(),
            crcStored = stored,
            crcComputed = crc(page),
            segments = segments,
        )
        at += length
    }
    return pages
}

/** The packets completed on [pages]. */
internal fun oggPackets(pages: List<OggPage>): List<ByteArray> {
    val packets: MutableList<ByteArray> = mutableListOf()
    var held = ByteArray(0)
    for (segment in pages.flatMap { it.segments }) {
        held += segment
        if (segment.size < 255) {
            packets += held
            held = ByteArray(0)
        }
    }
    return packets
}

internal fun little(bytes: ByteArray, at: Int, size: Int): Long {
    var value = 0L
    for (index in size - 1 downTo 0) value = (value shl 8) or (bytes[at + index].toLong() and 0xFF)
    return value
}

/** The Ogg CRC, bit by bit: independent of the table of the writer. */
private fun crc(bytes: ByteArray): Int {
    var crc = 0
    for (byte in bytes) {
        crc = crc xor ((byte.toInt() and 0xFF) shl 24)
        repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
    }
    return crc
}
