package io.github.jamal_wia.kmptoolkit.files

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.internal.NioFileSystemOps
import io.github.jamal_wia.kmptoolkit.files.internal.OwnerOnlyAttributes
import io.github.jamal_wia.kmptoolkit.files.internal.WINDOWS_RENAME_BACKOFF_MILLIS
import io.github.jamal_wia.kmptoolkit.files.spi.FileOpException
import java.io.File
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The Windows rename retry (05-platform-notes): a target that readers reopen without a pause must still be replaced
 * once it is free within about 2 s. The platform move and the pause are scripted, so the tests need no Windows host,
 * no reader thread and no clock: the verdict is the number of tries and the pauses asked for.
 */
@OptIn(ToolkitInternalApi::class)
class WindowsRenameRetryBudgetTest {
    private lateinit var root: File

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("kmptoolkit-files-budget").toFile()
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    private class Script(private val refusals: Int) {
        var moves: Int = 0
        val pauses: MutableList<Long> = mutableListOf()

        fun move(from: Path, to: Path) {
            moves++
            if (moves <= refusals) throw AccessDeniedException(to.toString())
        }
    }

    private fun opsOver(script: Script, windows: Boolean = true): NioFileSystemOps =
        NioFileSystemOps(
            ownerOnlyAttributes = OwnerOnlyAttributes(false),
            atomicMove = script::move,
            pause = { millis: Long -> script.pauses.add(millis) },
            windowsPaths = windows,
        )

    private val from: String get() = File(root, "from").path
    private val to: String get() = File(root, "to").path

    @Test
    fun `the backoff is about two seconds in total over many tries`() {
        val total: Long = WINDOWS_RENAME_BACKOFF_MILLIS.sum()
        assertTrue(total in 1_900L..2_200L, "total $total ms")
        assertTrue(WINDOWS_RENAME_BACKOFF_MILLIS.size >= 40, "${WINDOWS_RENAME_BACKOFF_MILLIS.size} pauses")
        assertTrue(WINDOWS_RENAME_BACKOFF_MILLIS.all { it in 1L..50L })
    }

    @Test
    fun `a target free again at the last allowed try is replaced`() {
        val script = Script(refusals = WINDOWS_RENAME_BACKOFF_MILLIS.size)
        opsOver(script).rename(from, to)
        assertEquals(WINDOWS_RENAME_BACKOFF_MILLIS.size + 1, script.moves)
        assertEquals(WINDOWS_RENAME_BACKOFF_MILLIS.toList(), script.pauses)
    }

    @Test
    fun `a target still refused after the last try is AccessDenied and the pauses sum to the budget`() {
        val script = Script(refusals = Int.MAX_VALUE)
        val failure: FileOpException = assertFailsWith { opsOver(script).rename(from, to) }
        assertEquals(FileError.AccessDenied(to), failure.error)
        assertEquals(WINDOWS_RENAME_BACKOFF_MILLIS.size + 1, script.moves)
        assertEquals(WINDOWS_RENAME_BACKOFF_MILLIS.sum(), script.pauses.sum())
    }

    @Test
    fun `a host without Windows path rules is not retried`() {
        val script = Script(refusals = Int.MAX_VALUE)
        val failure: FileOpException = assertFailsWith { opsOver(script, windows = false).rename(from, to) }
        assertEquals(FileError.AccessDenied(to), failure.error)
        assertEquals(1, script.moves)
        assertTrue(script.pauses.isEmpty())
    }
}
