// r6-Q10: copy to kmptoolkit-files/src/androidHostTest/kotlin/io/github/jamal_wia/kmptoolkit/files/AppDirectoriesNullDirectoryQBreakerR6Test.kt (package ...files) then:
// cd <worktree> && ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-files:testAndroidHostTest --tests 'io.github.jamal_wia.kmptoolkit.files.AppDirectoriesNullDirectoryQBreakerR6Test' --rerun   (1 of 1 red, the control inside it passes)
package io.github.jamal_wia.kmptoolkit.files

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * docs/kmptoolkit-files/01-overview.md and 04-api-reference.md: "Every failure is a value. No function throws except the
 * documented IllegalArgumentExceptions", and `AppDirectories.directory` returns a `FileResult<String>` whose only documented
 * throw is a name that is not a plain file name.
 *
 * `Context.getFilesDir()`, `getNoBackupFilesDir()` and `getCacheDir()` answer `null` on a device whose data partition is in
 * trouble (the long-reported "getFilesDir() returns null" crash). The platform answered; the module must report it as a
 * `FileResult.Failure`, not throw a NullPointerException out of a function that returns a result.
 */
@RunWith(RobolectricTestRunner::class)
class AppDirectoriesNullDirectoryQBreakerR6Test {

    private val real: Context get() = ApplicationProvider.getApplicationContext()

    /** A context whose directories are missing; its `applicationContext` is itself, so the factory cannot dodge it. */
    private class NoDirectoriesContext(base: Context, private val present: Set<String>) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File? = if ("files" in present) super.getFilesDir() else null
        override fun getNoBackupFilesDir(): File? = if ("nobackup" in present) super.getNoBackupFilesDir() else null
        override fun getCacheDir(): File? = if ("cache" in present) super.getCacheDir() else null
    }

    private fun outcome(files: AppDirectories, root: AppRoot): Result<FileResult<String>> =
        runCatching { files.directory(root, "qr6-child") }

    @Test
    fun `a directory request on a context that answers null for the root is a failure value for every root`() {
        // Control: with every directory present the same call succeeds, so the harness can tell a value from a throw.
        val healthy: AppDirectories = createAppDirectories(NoDirectoriesContext(real, setOf("files", "nobackup", "cache")))
        for (root: AppRoot in AppRoot.entries) {
            val control: Result<FileResult<String>> = outcome(healthy, root)
            assertTrue(control.getOrNull() is FileResult.Success, "control for $root: $control")
        }

        val broken: AppDirectories = createAppDirectories(NoDirectoriesContext(real, emptySet()))
        val thrown: MutableList<String> = mutableListOf()
        for (root: AppRoot in AppRoot.entries) {
            val result: Result<FileResult<String>> = outcome(broken, root)
            val value: FileResult<String>? = result.getOrNull()
            if (value == null) {
                thrown += "$root threw ${result.exceptionOrNull()}"
            } else if (value !is FileResult.Failure) {
                fail("$root answered $value for a root the platform has no directory for")
            }
        }
        assertTrue(thrown.isEmpty(), "AppDirectories.directory threw instead of returning a FileResult.Failure: $thrown")
    }
}
