package io.github.jamal_wia.kmptoolkit.files.testing

import io.github.jamal_wia.kmptoolkit.files.ClosedException
import io.github.jamal_wia.kmptoolkit.files.Durability
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.FileWriter
import io.github.jamal_wia.kmptoolkit.files.UnexpectedSizeException
import io.github.jamal_wia.kmptoolkit.files.errorOrNull
import io.github.jamal_wia.kmptoolkit.files.getOrNull
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Faults, crashes, free space and power loss around the writer of the published fake. */
class FakeFileWriterTest {

    private fun fake(content: String = "head"): FakeFileAccess {
        val fake: FakeFileAccess = FakeFileAccess()
        fake.createDirectory("/d")
        fake.createFile("/d/f", content.encodeToByteArray())
        return fake
    }

    private fun FakeFileAccess.writer(path: String = "/d/f"): FileWriter = assertNotNull(openWriter(path).getOrNull())

    private fun FakeFileAccess.text(path: String = "/d/f"): String? = readBytes(path, 1L shl 20).getOrNull()?.decodeToString()

    private fun bytes(text: String): ByteArray = text.encodeToByteArray()

    private fun countOf(fake: FakeFileAccess, operation: FakeOperation): Int = fake.operations.count { it.operation == operation }

    private val injected: FileError = FileError.Io("/d/f", 5, null)

    @Test
    fun `an injected fault surfaces at open write sync and close`() {
        val open: FakeFileAccess = fake()
        open.failNext(FakeOperation.OpenForWrite, injected)
        assertEquals(injected, open.openWriter("/d/f").errorOrNull())

        val fake: FakeFileAccess = fake()
        val writer: FileWriter = fake.writer()
        fake.failNext(FakeOperation.Write, injected, count = 2)
        assertEquals(injected, writer.append(bytes("x")).errorOrNull())
        assertEquals(injected, writer.writeAt(0, bytes("x")).errorOrNull())
        assertEquals(4L, writer.size, "a failed write leaves the size")
        assertEquals("head", fake.text())

        fake.failNext(FakeOperation.Sync, injected)
        assertEquals(injected, writer.sync().errorOrNull())

        fake.failNext(FakeOperation.Close, injected)
        assertEquals(injected, writer.close().errorOrNull())
        assertEquals(FileResult.Success(Unit), writer.close(), "a second close succeeds")
        assertIs<ClosedException>(assertIs<FileError.Io>(writer.append(bytes("x")).errorOrNull()).cause)
    }

    @Test
    fun `a directory sync fault fails only sync with the directory`() {
        val fake: FakeFileAccess = fake()
        val writer: FileWriter = fake.writer()
        fake.failNext(FakeOperation.SyncDirectory, FileError.Io("/d", 5, null))
        assertIs<FileError.Io>(writer.sync(Durability.SyncedWithDirectory).errorOrNull())
        assertEquals(FileResult.Success(Unit), writer.sync(Durability.Synced))
    }

    @Test
    fun `sync at each durability performs the matching operations`() {
        val fake: FakeFileAccess = fake()
        val writer: FileWriter = fake.writer()
        writer.sync(Durability.Buffered)
        assertEquals(0, countOf(fake, FakeOperation.Sync))
        writer.sync(Durability.Synced)
        assertEquals(1, countOf(fake, FakeOperation.Sync))
        assertEquals(0, countOf(fake, FakeOperation.SyncDirectory))
        writer.sync(Durability.SyncedWithDirectory)
        assertEquals(2, countOf(fake, FakeOperation.Sync))
        assertEquals(1, countOf(fake, FakeOperation.SyncDirectory))
    }

    @Test
    fun `an unexpected size closes the opened file`() {
        val fake: FakeFileAccess = fake()
        val error: FileError.Io = assertIs<FileError.Io>(fake.openWriter("/d/f", 3).errorOrNull())
        val cause: UnexpectedSizeException = assertIs<UnexpectedSizeException>(error.cause)
        assertEquals(3L, cause.expected)
        assertEquals(4L, cause.actual)
        assertEquals(1, countOf(fake, FakeOperation.OpenForWrite))
        assertEquals(1, countOf(fake, FakeOperation.Close))
    }

    @Test
    fun `power loss keeps only the synced bytes`() {
        val fake: FakeFileAccess = fake()
        fake.markAllDurable()
        val writer: FileWriter = fake.writer()
        writer.append(bytes("-synced"))
        writer.sync()
        writer.append(bytes("-lost"))
        writer.writeAt(0, bytes("HEAD"))
        fake.crashAfter(FakeOperation.Write)
        assertFailsWith<SimulatedCrash> { writer.append(bytes("!")) }
        assertFailsWith<SimulatedCrash> { writer.sync() }
        assertEquals("head-synced", fake.restartAfterCrash(CrashKind.PowerLoss).text())
    }

    @Test
    fun `process death keeps every written byte`() {
        val fake: FakeFileAccess = fake()
        val writer: FileWriter = fake.writer()
        fake.crashAfter(FakeOperation.Write)
        assertFailsWith<SimulatedCrash> { writer.append(bytes("-more")) }
        assertEquals("head-more", fake.restartAfterCrash().text())
    }

    @Test
    fun `a full volume refuses a growing write and changes nothing but allows overwriting`() {
        val fake: FakeFileAccess = fake()
        val writer: FileWriter = fake.writer()
        fake.freeSpaceBytes = 3
        assertIs<FileError.NoSpace>(writer.append(bytes("1234")).errorOrNull())
        assertEquals("head", fake.text())
        assertEquals(4L, writer.size)
        assertEquals(FileResult.Success(Unit), writer.writeAt(0, bytes("HEAD")))
        assertEquals(3L, fake.freeSpaceBytes, "overwriting uses no space")
        assertEquals(FileResult.Success(Unit), writer.writeAt(2, bytes("xxxxx")))
        assertEquals(0L, fake.freeSpaceBytes, "only the growth is charged")
        assertIs<FileError.NoSpace>(writer.writeAt(100, bytes("z")).errorOrNull())
        assertContentEquals(bytes("HExxxxx"), fake.readBytes("/d/f", 100).getOrNull())
    }

    @Test
    fun `the writer keeps the file it opened when the name is replaced or removed`() {
        val fake: FakeFileAccess = fake()
        val writer: FileWriter = fake.writer()
        fake.writeAtomically("/d/f", bytes("other"))
        assertEquals(FileResult.Success(5L), writer.append(bytes("!")))
        assertEquals("other", fake.text())
        fake.delete("/d/f")
        assertTrue(writer.append(bytes("!")) is FileResult.Success)
        assertEquals(null, fake.text())
    }

    @Test
    fun `operations of a writer are recorded with its path`() {
        val fake: FakeFileAccess = fake()
        val writer: FileWriter = fake.writer("/d/f/")
        assertEquals("/d/f", writer.path)
        writer.append(bytes("x"))
        writer.sync()
        writer.close()
        val mine: List<FakeOperationRecord> = fake.operations.filter { it.operation != FakeOperation.Metadata }
        assertEquals(
            listOf(FakeOperation.OpenForWrite, FakeOperation.Write, FakeOperation.Sync, FakeOperation.Close),
            mine.map { it.operation },
        )
        assertTrue(mine.all { it.path == "/d/f" })
    }
}
