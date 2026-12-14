package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.FileWriter

private val CRC_TABLE: IntArray = IntArray(256) { index ->
    var crc: Int = index shl 24
    repeat(8) { crc = if (crc and Int.MIN_VALUE != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
    crc
}

/** The CRC of an Ogg page: polynomial 0x04C11DB7, not reflected, initial value 0, no final xor. */
internal fun oggCrc(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
    var crc = 0
    for (i in offset until offset + length) {
        crc = (crc shl 8) xor CRC_TABLE[(crc ushr 24) xor (bytes[i].toInt() and 0xFF)]
    }
    return crc
}

/**
 * Packs packets into the pages of one Ogg logical stream and appends each page to [writer] as soon as it is full or
 * flushed, so a cut-off file keeps every whole page. It does not close [writer]. After a failed write every later
 * call returns that failure.
 *
 * Public for the optional encoder modules of this suite only.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public class OggPageWriter(
    private val writer: FileWriter,
    private val serialNumber: Int,
) {
    private val lacing: ByteArray = ByteArray(255)
    private var segments: Int = 0
    private val body: ByteArray = ByteArray(255 * 255)
    private var bodySize: Int = 0
    private var sequence: Int = 0
    private var granule: Long = -1
    private var continued: Boolean = false
    private var ended: Boolean = false
    private var failure: FileResult.Failure? = null

    /**
     * Adds one [packet]. [granulePosition] is the position after it, written on the page on which it ends.
     * [flush] ends the page after the packet; [endOfStream] also marks it as the last one.
     */
    public fun writePacket(
        packet: ByteArray,
        granulePosition: Long,
        flush: Boolean = false,
        endOfStream: Boolean = false,
    ): FileResult<Unit> {
        failure?.let { return it }
        check(!ended) { "the stream has ended" }
        var offset = 0
        while (true) {
            if (segments == 255) {
                emit(last = false, nextContinued = offset > 0)?.let { return it }
            }
            val size: Int = minOf(255, packet.size - offset)
            lacing[segments++] = size.toByte()
            packet.copyInto(body, bodySize, offset, offset + size)
            bodySize += size
            offset += size
            // A packet ends with a segment shorter than 255, which for a multiple of 255 is an empty one.
            if (size < 255) break
        }
        granule = granulePosition
        if (flush || endOfStream) emit(last = endOfStream, nextContinued = false)?.let { return it }
        if (endOfStream) ended = true
        return FileResult.Success(Unit)
    }

    private fun emit(last: Boolean, nextContinued: Boolean): FileResult.Failure? {
        val page = ByteArray(27 + segments + bodySize)
        "OggS".forEachIndexed { index, char -> page[index] = char.code.toByte() }
        var type = 0
        if (continued) type = type or 1
        if (sequence == 0) type = type or 2
        if (last) type = type or 4
        page[5] = type.toByte()
        for (byte in 0 until 8) page[6 + byte] = (granule shr (8 * byte)).toByte()
        for (byte in 0 until 4) page[14 + byte] = (serialNumber shr (8 * byte)).toByte()
        for (byte in 0 until 4) page[18 + byte] = (sequence shr (8 * byte)).toByte()
        page[26] = segments.toByte()
        lacing.copyInto(page, 27, 0, segments)
        body.copyInto(page, 27 + segments, 0, bodySize)
        val crc: Int = oggCrc(page)
        for (byte in 0 until 4) page[22 + byte] = (crc shr (8 * byte)).toByte()
        val written: FileResult<Long> = writer.append(page)
        if (written is FileResult.Failure) {
            failure = written
            return written
        }
        sequence++
        segments = 0
        bodySize = 0
        granule = -1
        continued = nextContinued
        return null
    }
}
