@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.files

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.internal.NioFileSystemOps
import io.github.jamal_wia.kmptoolkit.files.spi.FileOpException
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Assume

/**
 * What Windows answers for a replace of a junction and of a symbolic link to a directory (05-platform-notes, "What
 * Windows refuses differently"): the entry and its target stay. Skipped on other hosts.
 */
class WindowsJunctionTest {
    private val files: FileAccess = createFileAccess()
    private val root: File = Files.createTempDirectory("kmptoolkit-junction").toFile()
    private val target: File = File(root, "target")
    private val junction: File = File(root, "junction")
    private val source: File = File(root, "source")

    @AfterTest
    fun tearDown() {
        // The junction goes first, by itself: a recursive delete would walk through it.
        junction.delete()
        root.deleteRecursively()
    }

    private fun prepare() {
        Assume.assumeTrue("junctions are a Windows feature", hostUsesWindowsPaths)
        assertTrue(target.mkdir())
        File(target, "kept").writeText("kept")
        source.writeText("new")
    }

    private fun makeJunction() {
        prepare()
        val process: Process = ProcessBuilder("cmd", "/c", "mklink", "/J", junction.path, target.path)
            .redirectErrorStream(true)
            .start()
        val output: String = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), output)
    }

    private fun assertUntouched() {
        assertEquals("kept", File(junction, "kept").readText(), "the junction still leads to its target")
        assertEquals(listOf("kept"), target.list().orEmpty().toList())
        assertEquals("new", source.readText())
    }

    @Test
    fun `writeAtomically onto a junction is IsADirectory`() {
        makeJunction()
        assertEquals(FileError.IsADirectory(junction.path), files.writeAtomically(junction.path, byteArrayOf(1)).errorOrNull())
        assertUntouched()
    }

    @Test
    fun `move onto a junction is IsADirectory`() {
        makeJunction()
        assertEquals(FileError.IsADirectory(junction.path), files.move(source.path, junction.path).errorOrNull())
        assertUntouched()
    }

    @Test
    fun `a rename that meets a junction at its target is IsADirectory`() {
        makeJunction()
        // The ops alone, as when the junction appears after the engine looked at the target.
        val failure: FileOpException = assertFailsWith { NioFileSystemOps().rename(source.path, junction.path) }
        assertEquals(FileError.IsADirectory(junction.path), failure.error)
        assertUntouched()
    }

    @Test
    fun `move onto a symbolic link to a directory is Unsupported`() {
        prepare()
        val link: File = File(root, "link")
        Assume.assumeTrue("no symbolic link privilege", TestEnv.createSymbolicLink(link.path, target.path))
        assertEquals(FileError.Unsupported(link.path), files.move(source.path, link.path).errorOrNull())
        assertTrue(Files.isSymbolicLink(link.toPath()), "the link stays")
        assertEquals("kept", File(link, "kept").readText())
        assertEquals("new", source.readText())
    }
}
