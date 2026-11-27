package io.github.jamal_wia.kmptoolkit.files

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * docs/kmptoolkit-files/04-api-reference.md: "Failures are typed FileErrors inside FileResult" for `AppDirectories.directory`.
 * A platform root that is not what its name promises (a regular file where the directory should be, or a relative path) is
 * a typed failure, not a throw, and creates nothing. Control: a proper root succeeds in the same harness.
 */
@RunWith(RobolectricTestRunner::class)
class AppDirectoriesHostileRootQBreakerR6Test {

    private val real: Context get() = ApplicationProvider.getApplicationContext()
    private val scratch: File = File(real.cacheDir, "qr6-root")

    private class FixedFilesContext(base: Context, private val files: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
    }

    @AfterTest
    fun tearDown() {
        scratch.deleteRecursively()
    }

    @Test
    fun `a root that is a regular file is a typed failure and creates nothing`() {
        scratch.mkdirs()
        val control = createAppDirectories(FixedFilesContext(real, File(scratch, "dir")))
        assertTrue(control.directory(AppRoot.Files, "child") is FileResult.Success, "control: a proper root succeeds")

        val asFile = File(scratch, "plain")
        asFile.writeText("not a directory")
        val result: Result<FileResult<String>> =
            runCatching { createAppDirectories(FixedFilesContext(real, asFile)).directory(AppRoot.Files, "child") }
        assertTrue(result.isSuccess, "directory() threw ${result.exceptionOrNull()}")
        val failure = assertIs<FileResult.Failure>(result.getOrThrow())
        assertTrue(failure.error is FileError.NotADirectory, "error ${failure.error}")
        assertEquals("not a directory", asFile.readText(), "the file under the root's name was touched")
    }

    @Test
    fun `a relative root is a typed failure`() {
        val result: Result<FileResult<String>> =
            runCatching { createAppDirectories(FixedFilesContext(real, File("relative-root-qr6"))).directory(AppRoot.Files, "child") }
        assertTrue(result.isSuccess, "directory() threw ${result.exceptionOrNull()}")
        val failure = assertIs<FileResult.Failure>(result.getOrThrow())
        assertTrue(failure.error is FileError.InvalidPath, "error ${failure.error}")
        assertTrue(!File("relative-root-qr6").exists(), "a relative root was created in the working directory")
    }
}
