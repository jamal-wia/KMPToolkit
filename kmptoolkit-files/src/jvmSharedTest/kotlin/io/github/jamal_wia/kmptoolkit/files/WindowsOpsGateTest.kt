@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.files

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.internal.NioFileSystemOps
import io.github.jamal_wia.kmptoolkit.files.internal.PathAccessGate
import io.github.jamal_wia.kmptoolkit.files.spi.ReadableFile
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The in-process coordination of the Windows ops, one forced interleaving per test: the caller under test parks at the
 * gate, which is observed through the gate, and goes on only once the other side lets go. Skipped on other hosts, whose
 * file systems need no coordination.
 */
class WindowsOpsGateTest {
    private val ops: NioFileSystemOps = NioFileSystemOps()
    private val root: String = TestEnv.newRoot()

    @AfterTest
    fun tearDown() {
        TestEnv.deleteTree(root)
    }

    private fun windowsOnly() {
        if (!hostUsesWindowsPaths) TestEnv.skip("the gate coordinates only on Windows")
    }

    private fun path(name: String): String = File(root, name).path

    private fun put(name: String): String = path(name).also { File(it).writeText("x") }

    /** Runs [block] on a thread and returns once it waits at [gate] for [path]. */
    private fun parked(gate: PathAccessGate, path: String, block: () -> Unit): Parked {
        var failure: Throwable? = null
        val caller: Thread = thread { failure = runCatching(block).exceptionOrNull() }
        // A hang guard, not a verdict: the wait ends when the caller is queued at the gate.
        // timing-hygiene-ignore: TH2 bound the deadline only turns a hang into a failure
        val deadline: Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (gate.waitingOn(path) == 0) {
            check(caller.isAlive) { "the call finished without waiting at the gate: $failure" }
            // timing-hygiene-ignore: TH2 bound the deadline only turns a hang into a failure
            check(System.nanoTime() < deadline) { "the call never reached the gate" }
            Thread.yield()
        }
        return Parked {
            caller.join(60_000)
            check(!caller.isAlive) { "the call never finished" }
            failure?.let { throw it }
        }
    }

    private fun interface Parked {
        fun finish()
    }

    @Test
    fun `a removal waits for a reader of the path`() {
        windowsOnly()
        val file: String = put("a")
        val reader: ReadableFile = ops.openForRead(file)
        val removal: Parked = parked(NioFileSystemOps.gate, file) { ops.remove(file) }
        assertTrue(File(file).exists(), "removed under an open reader")
        reader.close()
        removal.finish()
        assertTrue(!File(file).exists())
    }

    @Test
    fun `a link waits for a reader of the linked file`() {
        windowsOnly()
        val file: String = put("a")
        val reader: ReadableFile = ops.openForRead(file)
        val link: Parked = parked(NioFileSystemOps.gate, file) { ops.link(file, path("b")) }
        assertTrue(!File(path("b")).exists())
        reader.close()
        link.finish()
        assertTrue(File(path("b")).exists())
    }

    @Test
    fun `a stat waits while the path is being replaced or removed`() {
        windowsOnly()
        val file: String = put("a")
        val permit: PathAccessGate.Permit = NioFileSystemOps.gate.exclusive(file)
        var found: Any? = null
        val stat: Parked = parked(NioFileSystemOps.gate, file) { found = ops.metadata(file, false) }
        assertNull(found)
        permit.release()
        stat.finish()
        assertNotNull(found)
    }

    @Test
    fun `a rename into a directory waits for a listing of it`() {
        windowsOnly()
        val source: String = put("a")
        val permit: PathAccessGate.Permit = NioFileSystemOps.directoryGate.exclusive(root)
        val rename: Parked = parked(NioFileSystemOps.directoryGate, root) { ops.rename(source, path("b")) }
        assertTrue(File(source).exists(), "renamed during a listing")
        permit.release()
        rename.finish()
        assertTrue(File(path("b")).exists())
    }

    @Test
    fun `a listing waits for a rename in its directory`() {
        windowsOnly()
        put("a")
        val permit: PathAccessGate.Permit = NioFileSystemOps.directoryGate.shared(root)
        var listed: List<String>? = null
        val listing: Parked = parked(NioFileSystemOps.directoryGate, root) { listed = ops.list(root) }
        assertNull(listed)
        permit.release()
        listing.finish()
        assertEquals(listOf("a"), listed)
    }

    @Test
    fun `a path below a regular file is NotADirectory for a listing`() {
        val file: String = put("f")
        val below: String = File(file, "x").path
        assertEquals(FileError.NotADirectory(below), createFileAccess().list(below).errorOrNull())
    }

    @Test
    fun `a directory is never moved onto a file`() {
        File(path("d")).mkdir()
        val file: String = put("f")
        assertEquals(FileError.NotADirectory(file), createFileAccess().move(path("d"), file).errorOrNull())
        assertTrue(File(path("d")).isDirectory && File(file).isFile, "both entries stay as they were")
    }
}
