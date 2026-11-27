package io.github.jamal_wia.kmptoolkit.files

import io.github.jamal_wia.kmptoolkit.files.internal.AppDirectoriesImpl
import io.github.jamal_wia.kmptoolkit.files.internal.BackupSupport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** 04-api-reference.md: a root the platform names no directory for, as Android and iOS can answer. */
class AppDirectoriesNoRootTest {

    private fun withoutRoots(support: BackupSupport): AppDirectories = AppDirectoriesImpl(
        files = createFileAccess(),
        rootPaths = { null },
        support = { support },
        exclude = { error("nothing was created, so nothing can be marked") },
    )

    @Test
    fun `directory answers Io without a path whatever the backup mode`() {
        for (support: BackupSupport in BackupSupport.entries) {
            for (root: AppRoot in AppRoot.entries) {
                for (backup: Backup in Backup.entries) {
                    assertEquals(
                        FileResult.Failure(FileError.Io(path = null)),
                        withoutRoots(support).directory(root, "child", backup),
                        "$support $root $backup",
                    )
                }
            }
        }
    }

    @Test
    fun `a name that is not plain still throws before the root is asked for`() {
        assertFailsWith<IllegalArgumentException> {
            withoutRoots(BackupSupport.NotBackedUp).directory(AppRoot.Files, "a/b")
        }
    }

    @Test
    fun `rootPath throws IllegalStateException`() {
        for (root: AppRoot in AppRoot.entries) {
            assertFailsWith<IllegalStateException> { withoutRoots(BackupSupport.NotBackedUp).rootPath(root) }
        }
    }
}
