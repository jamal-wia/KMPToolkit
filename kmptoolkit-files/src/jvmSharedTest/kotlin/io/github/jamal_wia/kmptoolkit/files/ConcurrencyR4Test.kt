package io.github.jamal_wia.kmptoolkit.files

import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Round 4 of the breaker for unit G (character: consumers under concurrency): a replace of a file that a reader holds
 * open, on the real file system.
 */
class ConcurrencyR4Test {
    private val files: FileAccess = createFileAccess()
    private lateinit var root: File

    // path-hygiene-ignore: PH1 the separator is read only to skip the open-file test on a Windows host, where an open file legitimately blocks a replace (documented); it is never joined into a path
    private val windowsHost: Boolean = File.separatorChar == '\\'

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("kmptoolkit-concurrency-r4").toRealPath().toFile()
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun uniform(byte: Int, size: Int): ByteArray = ByteArray(size) { byte.toByte() }

    private fun isWhole(bytes: ByteArray, size: Int): Boolean = bytes.size == size && bytes.all { it == bytes[0] }

    @Test
    fun `a move over an open file leaves the open reader on the whole old content`() {
        if (windowsHost) return // documented: on Windows an open file can make the replace fail with AccessDenied
        val target: File = File(root, "open")
        target.writeBytes(uniform(1, 100_000))
        FileInputStream(target).use { open: FileInputStream ->
            val first: ByteArray = open.readNBytes(10)
            File(root, "new").writeBytes(uniform(2, 100_000))
            assertTrue(files.move(File(root, "new").path, target.path) is FileResult.Success<*>)
            assertTrue(files.writeAtomically(target.path, uniform(3, 100_000)) is FileResult.Success<*>)
            val rest: ByteArray = open.readAllBytes()
            assertTrue(isWhole(first + rest, 100_000) && first[0] == 1.toByte(), "the open handle keeps the old inode, whole")
        }
        assertTrue(files.delete(target.path) is FileResult.Success<*>)
        assertEquals(emptyList(), root.list()!!.toList())
    }
}
