package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Round 4, unit B (mutant survivor M10 of this round): the copy of a non-file asset is deleted on every path that does
 * not hand it to a media. Sentence: `ResolvedMedia.temporaryFile` "a file extracted for this media alone, deleted when
 * the media is unloaded" and AssetCopies "the set is bounded by the number of live sessions": a copy whose stream fails
 * half way, whose open fails, whose close fails after a full read, or which dies with an Error belongs to no media and
 * must not stay on disk or in the registry.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjFailedCopyAdvB4Test {

    private enum class Failure { OPEN, READ_FIRST, READ_LATER, CLOSE_AFTER_FULL_READ, ERROR_ON_READ }

    private class Loader(private val failure: Failure) : ClassLoader(null) {
        private val handler: URLStreamHandler = object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = object : URLConnection(url) {
                override fun connect() = Unit
                override fun getInputStream(): InputStream {
                    if (failure == Failure.OPEN) throw IOException("cannot open the entry")
                    return object : InputStream() {
                        private var served = 0
                        override fun read(): Int = throw IOException("single reads are not used")
                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                            return when (failure) {
                                Failure.READ_FIRST -> throw IOException("broken from the first byte")
                                Failure.ERROR_ON_READ -> throw StackOverflowError("native failure in the stream")
                                Failure.READ_LATER -> if (served++ == 0) { buffer[offset] = 1; 1 } else throw IOException("broken half way")
                                else -> if (served++ == 0) { buffer[offset] = 1; 1 } else -1
                            }
                        }
                        override fun close() {
                            if (failure == Failure.CLOSE_AFTER_FULL_READ) throw IOException("close failed after a full read")
                        }
                    }
                }
            }
        }

        override fun getResource(name: String): URL? = if (name.endsWith(SUFFIX)) URL(null, "kmptb4://assets/$name", handler) else null
    }

    private fun ownCopiesOnDisk(): Int {
        // timing-hygiene-ignore: TH4 private-dir the library makes its copies in the system temp directory; only this test's own extension is listed, nothing is created or deleted here
        val tmp = File(System.getProperty("java.io.tmpdir"))
        return tmp.listFiles { file: File -> file.name.startsWith("kmptoolkit-video-") && file.name.endsWith(SUFFIX) }?.size ?: 0
    }

    @Test
    fun `a copy that fails on any path leaves no file and no registry entry`() {
        val baselineLive: Int = AssetCopies.liveCount
        val baselineDisk: Int = ownCopiesOnDisk()
        for (failure: Failure in Failure.entries) {
            repeat(ROUNDS) { round: Int ->
                val thrown: Throwable = assertFailsWith<Throwable>("$failure round $round: the resolution must fail") {
                    VlcMediaResolver.resolve(VideoSource.Asset("clip$SUFFIX"), Loader(failure))
                }
                assertTrue(thrown is IOException || thrown is StackOverflowError, "$failure: unexpected $thrown")
            }
            assertEquals(baselineLive, AssetCopies.liveCount, "$failure: copies leaked in the registry")
            assertEquals(baselineDisk, ownCopiesOnDisk(), "$failure: copies leaked on disk")
        }
        // Control: the check can fail. A resolution that succeeds leaves exactly one copy until it is discarded.
        val kept: ResolvedMedia = VlcMediaResolver.resolve(VideoSource.Asset("clip$SUFFIX"), ReadableLoader)
        assertEquals(baselineLive + 1, AssetCopies.liveCount, "control: a successful copy is not registered")
        assertEquals(baselineDisk + 1, ownCopiesOnDisk(), "control: a successful copy is not on disk")
        kept.discard()
        assertEquals(baselineLive, AssetCopies.liveCount)
        assertEquals(baselineDisk, ownCopiesOnDisk())
    }

    private object ReadableLoader : ClassLoader(null) {
        private val handler: URLStreamHandler = object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = object : URLConnection(url) {
                override fun connect() = Unit
                override fun getInputStream(): InputStream = byteArrayOf(1, 2, 3).inputStream()
            }
        }

        override fun getResource(name: String): URL? = if (name.endsWith(SUFFIX)) URL(null, "kmptb4://assets/$name", handler) else null
    }

    private companion object {
        const val SUFFIX: String = ".b4fail"
        const val ROUNDS: Int = 50
    }
}
