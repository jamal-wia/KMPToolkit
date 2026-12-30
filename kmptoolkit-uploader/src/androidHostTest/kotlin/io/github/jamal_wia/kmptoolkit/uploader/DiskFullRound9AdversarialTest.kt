package io.github.jamal_wia.kmptoolkit.uploader

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileProtection
import io.github.jamal_wia.kmptoolkit.files.createFileAccess
import io.github.jamal_wia.kmptoolkit.files.spi.FileOpException
import io.github.jamal_wia.kmptoolkit.files.spi.FileSystemOps
import io.github.jamal_wia.kmptoolkit.files.spi.WritableFile
import io.github.jamal_wia.kmptoolkit.files.spi.fileAccessOver
import io.github.jamal_wia.kmptoolkit.testsupport.PathSyntax
import io.github.jamal_wia.kmptoolkit.testsupport.TestHost
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The journal writes of [DiskFullRound9AdversarialTest] on a disk that refuses a file longer than [LIMIT_BYTES]: on POSIX
 * in a child process with that file size limit (`ulimit -f`), so a big write fails with `EFBIG` as on a full disk; on
 * Windows, which has no such limit, in this process over a [FullDiskFileAccess]. It reports what the journal did.
 */
internal object Round9DiskFullChild {
    const val LIMIT_BYTES: Long = 100 * 512

    @JvmStatic
    fun main(args: Array<String>) {
        run(File(args[0]), createFileAccess(), System.out)
    }

    fun run(root: File, files: FileAccess, out: PrintStream) {
        val outcomes = File(root, "outcomes")
        val partial = File(root, "partial")
        val journal = OutcomeJournal(AndroidOutcomeStorage(outcomes, partial, files = files), UploaderClock.System)
        val small = UploadResponse(200, mapOf("a" to "b"), ByteArray(64), false)
        val big = UploadResponse(200, mapOf("a" to "b"), ByteArray(400_000) { it.toByte() }, false)
        out.println("small=${journal.record("keep", small)}")
        val bigResult: Boolean = try {
            journal.record("big", big)
        } catch (e: Throwable) {
            out.println("bigThrew=${e::class.simpleName}")
            false
        }
        out.println("big=$bigResult")
        // A second big write over an existing entry: the old entry must survive a failed replacement.
        out.println("replace=${journal.record("keep", big)}")
        out.println("keepValid=${journal.inspect("keep") is JournalEntry.Valid}")
        out.println("keepBodySize=${(journal.inspect("keep") as? JournalEntry.Valid)?.response?.bodySize}")
        out.println("bigAbsent=${journal.inspect("big") == JournalEntry.Absent}")
        out.println("staged=${partial.list()?.size ?: 0}")
        out.println("after=${journal.record("after", small)}")
        out.flush()
    }
}

/**
 * The real file engine over the real file system, except that no file grows past [limit] bytes: the write that would do
 * it stores what still fits and fails with [FileError.NoSpace], as a full disk does.
 */
@OptIn(ToolkitInternalApi::class)
private fun FullDiskFileAccess(limit: Long): FileAccess {
    val engine: FileAccess = createFileAccess()
    // The engine has no accessor for the operations it runs on; the test wraps them to keep the real ones underneath.
    val real: FileSystemOps = engine.javaClass.getDeclaredField("ops").apply { isAccessible = true }.get(engine) as FileSystemOps
    fun limited(file: WritableFile, path: String): WritableFile = object : WritableFile by file {
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            val room: Long = (limit - file.size()).coerceAtLeast(0L)
            file.write(bytes, offset, minOf(length.toLong(), room).toInt())
            if (length > room) throw FileOpException(FileError.NoSpace(path))
        }
    }
    val full: FileSystemOps = object : FileSystemOps by real {
        override fun createNew(path: String, protection: FileProtection, ownerOnly: Boolean): WritableFile =
            limited(real.createNew(path, protection, ownerOnly), path)

        override fun openForWrite(path: String): WritableFile = limited(real.openForWrite(path), path)
    }
    return fileAccessOver(full)
}

/**
 * Round 9 (A2), environment hostility, storage: a journal write that runs out of room (see [Round9DiskFullChild] for how each
 * host makes a disk full). The write reports `false`, no half
 * entry and no staging file stays, an entry already on disk survives a failed replacement, and the journal writes again.
 */
class DiskFullRound9AdversarialTest {

    private val root: File = Files.createTempDirectory("r9-full").toFile()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun `a write that runs out of room reports false, leaves nothing half, keeps the old entry and recovers`() {
        val output: String = if (TestHost.pathSyntax == PathSyntax.WINDOWS) runInProcess() else runInLimitedChild()
        val lines: Map<String, String> = output.lines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("true", lines["small"], output)
        assertEquals("false", lines["big"], "a write the disk refused was reported as journaled: $output")
        assertEquals(null, lines["bigThrew"], "the journal threw: $output")
        assertEquals("false", lines["replace"], output)
        assertEquals("true", lines["keepValid"], "the old entry did not survive a failed replacement: $output")
        assertEquals("64", lines["keepBodySize"], "the old entry changed: $output")
        assertEquals("true", lines["bigAbsent"], "a half entry stayed: $output")
        assertEquals("0", lines["staged"], "a staging file was left behind: $output")
        assertEquals("true", lines["after"], "the journal did not write again: $output")
    }

    private fun runInProcess(): String {
        val bytes = ByteArrayOutputStream()
        PrintStream(bytes, true).use { Round9DiskFullChild.run(root, FullDiskFileAccess(Round9DiskFullChild.LIMIT_BYTES), it) }
        return bytes.toString()
    }

    private fun runInLimitedChild(): String {
        val java: String = File(File(System.getProperty("java.home"), "bin"), "java").path
        val process: Process = ProcessBuilder(
            "/bin/sh", "-c", "ulimit -f 100 && exec \"\$1\" -cp \"\$2\" ${Round9DiskFullChild::class.java.name} \"\$3\"",
            "sh", java, System.getProperty("java.class.path"), root.path,
        ).redirectErrorStream(true).start()
        val finished: Boolean = process.waitFor(90, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        val output: String = process.inputStream.bufferedReader().readText()
        assertTrue(finished, "the child did not finish: $output")
        return output
    }
}
