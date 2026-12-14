package io.github.jamal_wia.kmptoolkit.uploader

import java.io.File
import java.nio.file.Files
import io.github.jamal_wia.kmptoolkit.testsupport.TestFs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Round 7 (resource accounting after failures): a journal write that cannot complete (the entry directory or the staging
 * directory refuses the file) reports `false` without throwing, leaves no staging file and no descriptor behind, and the
 * journal works again once the directory is writable. Skipped where the process can write into a read-only directory.
 */
class JournalFailureResourcesRound7AdversarialTest {

    private val root: File = Files.createTempDirectory("r7-fail").toFile()
    private val outcomes = File(root, "outcomes")
    private val partial = File(root, "partial")
    private val journal = OutcomeJournal(AndroidOutcomeStorage(outcomes, partial), UploaderClock.System)
    private val response = UploadResponse(200, mapOf("a" to "b"), ByteArray(2_048), false)

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun openFds(): Long = TestFs.openHandles(root)

    @Test
    fun `a write the entry directory refuses leaves no staging file and no descriptor`() {
        assertTrue(journal.record("seed", response))
        val restore: AutoCloseable = TestFs.makeUnwritable(outcomes)
        assertFalse(File(outcomes, "probe").also { runCatching { it.createNewFile() } }.exists(), "control: the directory refuses files")
        val before: Long = openFds()
        repeat(300) { n -> assertFalse(journal.record("blocked-$n", response), "a refused write was reported as journaled") }
        assertEquals(emptyList(), partial.list()?.toList().orEmpty(), "staging files were left behind")
        assertTrue(openFds() - before <= 4, "descriptors grew from $before to ${openFds()}")
        restore.close()
        assertTrue(journal.record("after", response), "the journal did not recover once the directory was writable")
        assertTrue(journal.inspect("after") is JournalEntry.Valid)
        assertTrue(journal.inspect("seed") is JournalEntry.Valid, "an entry written before the failures was lost")
    }

    @Test
    fun `a write the staging directory refuses leaves nothing and recovers`() {
        assertTrue(journal.record("seed", response))
        val restore: AutoCloseable = TestFs.makeUnwritable(partial)
        assertFalse(File(partial, "probe").also { runCatching { it.createNewFile() } }.exists(), "control: the directory refuses files")
        val before: Long = openFds()
        repeat(300) { n -> assertFalse(journal.record("blocked-$n", response)) }
        assertTrue(openFds() - before <= 4, "descriptors grew from $before to ${openFds()}")
        assertEquals(listOf("seed"), outcomes.list()?.toList().orEmpty().sorted(), "an entry appeared for a refused write")
        restore.close()
        assertTrue(journal.record("after", response))
    }
}
