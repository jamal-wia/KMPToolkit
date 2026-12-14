@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.formats

import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg.OggOpusStream
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg.opusHead
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.getOrNull
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class OggOpusStreamTest {

    /** The header type and granule position of every page. */
    private fun pages(bytes: ByteArray): List<Pair<Int, Long>> {
        val result: MutableList<Pair<Int, Long>> = mutableListOf()
        var at = 0
        while (at < bytes.size) {
            assertEquals("OggS", bytes.decodeToString(at, at + 4))
            var granule = 0L
            for (byte in 7 downTo 0) granule = (granule shl 8) or (bytes[at + 6 + byte].toLong() and 0xFF)
            val segments: Int = bytes[at + 26].toInt() and 0xFF
            var body = 0
            for (i in 0 until segments) body += bytes[at + 27 + i].toInt() and 0xFF
            result += (bytes[at + 5].toInt() to granule)
            at += 27 + segments + body
        }
        return result
    }

    private fun written(packets: Int, finish: Boolean): List<Pair<Int, Long>> {
        val files = FakeFileAccess()
        val path = "/opus.ogg"
        val writer = assertNotNull(files.createWriter(path).getOrNull())
        val stream = assertNotNull(OggOpusStream.open(writer, opusHead(1, 312, 48_000)).getOrNull())
        for (i in 1..packets) assertNotNull(stream.write(ByteArray(10), i * 960L).getOrNull())
        if (finish) assertNotNull(stream.finish().getOrNull())
        writer.close()
        return pages(assertNotNull(files.readBytes(path, 1L shl 20).getOrNull()))
    }

    @Test
    fun theHeadersAreTwoPagesAndTheLastPageEndsTheStream() {
        assertEquals(listOf(2 to 0L, 0 to 0L, 4 to 2_880L), written(packets = 3, finish = true))
    }

    @Test
    fun aCutOffStreamKeepsEveryFullPage() {
        assertEquals(listOf(2 to 0L, 0 to 0L, 0 to 48_000L), written(packets = 60, finish = false))
    }
}
