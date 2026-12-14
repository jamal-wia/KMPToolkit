package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.createFileAccess
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import io.github.jamal_wia.kmptoolkit.testsupport.TestPaths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import org.junit.Assume.assumeTrue

internal class RecorderRealFilesJvmTest : RecorderRealFilesTests() {
    override val files: FileAccess = createFileAccess()

    override fun newRoot(): String = Files.createTempDirectory("recorder").toRealPath().toString()

    override fun deleteTree(path: String) {
        // Links are removed, never followed.
        Files.walk(Path.of(path)).use { walk -> walk.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }

    private fun link(path: String, target: String) {
        Files.createSymbolicLink(Path.of(path), Path.of(target))
    }

    /** Skips where the host does not let this user create links. */
    private fun assumeLinks() {
        val probe: Path = Path.of(TestPaths.join(root, "link-probe"))
        val made: Boolean = runCatching { Files.createSymbolicLink(probe, Path.of(root)) }.isSuccess
        if (made) Files.delete(probe)
        assumeTrue("symbolic links are not available", made)
    }

    private fun exists(path: String): Boolean = Files.exists(Path.of(path), LinkOption.NOFOLLOW_LINKS)

    private suspend fun TestScope.replacedByLink(target: String): Pair<Rig, String> {
        assumeLinks()
        val rig: Rig = rig()
        val path: String = prepared(rig, request()).single()
        record(rig)
        files.delete(path)
        link(path, target)
        return rig to path
    }

    @Test
    fun aDestinationReplacedByADanglingLinkIsNotACompleteFile() = recorderTest {
        val (rig, path) = replacedByLink(TestPaths.join(root, "nowhere"))
        assertTrue(stopped(rig).files.none { it.complete })
        rig.recorder.cancel()
        assertFalse(exists(TestPaths.join(root, "nowhere")))
    }

    @Test
    fun aDestinationReplacedByALinkToAFileLeavesTheTargetUntouched() = recorderTest {
        File(TestPaths.join(root, "target")).writeBytes(byteArrayOf(1, 2, 3))
        val (rig, _) = replacedByLink(TestPaths.join(root, "target"))
        stopped(rig)
        assertEquals(listOf<Byte>(1, 2, 3), File(TestPaths.join(root, "target")).readBytes().toList())
    }

    @Test
    fun cancelRemovesALinkThatTookTheFilesPlaceAndNeverItsTarget() = recorderTest {
        File(TestPaths.join(root, "target")).writeBytes(byteArrayOf(1, 2, 3))
        val (rig, path) = replacedByLink(TestPaths.join(root, "target"))
        rig.recorder.cancel()
        testScheduler.runCurrent()
        assertFalse(exists(path))
        assertTrue(exists(TestPaths.join(root, "target")))
    }

    @Test
    fun cancelLeavesADirectoryWithContentThatTookTheFilesPlace() = recorderTest {
        val rig: Rig = rig()
        val path: String = prepared(rig, request()).single()
        files.delete(path)
        File(path).mkdir()
        File(path, "theirs").writeBytes(byteArrayOf(1))
        rig.recorder.cancel()
        testScheduler.runCurrent()
        assertTrue(File(path, "theirs").exists())
    }
}
