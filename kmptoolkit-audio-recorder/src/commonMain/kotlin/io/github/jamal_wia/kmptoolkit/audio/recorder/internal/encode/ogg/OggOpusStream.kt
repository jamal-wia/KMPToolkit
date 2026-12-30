@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.FileWriter

/** One page about every second of 20 ms packets, so that a cut-off file loses at most that much. */
private const val PACKETS_PER_PAGE: Int = 50

/** A file holds one logical stream, so its serial number tells nothing apart. */
private const val SERIAL: Int = 1

/**
 * Opus packets in an Ogg stream (RFC 7845) over a writer it does not close. The last packet is held back until the
 * next one or [finish], so that the page holding it can be marked as the end of the stream.
 *
 * Public for the optional encoder modules of this suite only.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public class OggOpusStream private constructor(private val pages: OggPageWriter) {
    private var held: ByteArray? = null
    private var heldEnd: Long = 0
    private var written: Int = 0

    /**
     * Adds one packet; a failure when the file cannot be written. [endFrames] is the granule position after it:
     * samples of all packets so far at 48 kHz, pre-skip included.
     */
    public fun write(packet: ByteArray, endFrames: Long): FileResult<Unit> {
        val done: FileResult<Unit> = emit(last = false)
        held = packet.copyOf()
        heldEnd = endFrames
        return done
    }

    /** Writes the held packet as the last one; a failure when the file cannot be written. */
    public fun finish(): FileResult<Unit> = emit(last = true)

    private fun emit(last: Boolean): FileResult<Unit> {
        val packet: ByteArray = held ?: return FileResult.Success(Unit)
        held = null
        val flush: Boolean = ++written % PACKETS_PER_PAGE == 0
        return pages.writePacket(packet, heldEnd, flush, last)
    }

    public companion object {
        /** Writes the two header pages, the comment header naming [vendor]. */
        public fun open(
            writer: FileWriter,
            head: ByteArray,
            vendor: String = "kmptoolkit",
        ): FileResult<OggOpusStream> {
            val pages = OggPageWriter(writer, SERIAL)
            val first: FileResult<Unit> = pages.writePacket(head, 0, flush = true)
            if (first is FileResult.Failure) return first
            val second: FileResult<Unit> = pages.writePacket(opusTags(vendor), 0, flush = true)
            if (second is FileResult.Failure) return second
            return FileResult.Success(OggOpusStream(pages))
        }
    }
}
