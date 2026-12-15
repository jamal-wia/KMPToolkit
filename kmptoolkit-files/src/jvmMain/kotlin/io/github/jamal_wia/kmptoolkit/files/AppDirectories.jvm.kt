package io.github.jamal_wia.kmptoolkit.files

import io.github.jamal_wia.kmptoolkit.files.internal.AppDirectoriesImpl
import io.github.jamal_wia.kmptoolkit.files.internal.BackupSupport
import io.github.jamal_wia.kmptoolkit.files.internal.PathRules
import io.github.jamal_wia.kmptoolkit.files.internal.pathRulesOf

/**
 * The [AppDirectories] of a desktop app: the roots are the directories given here. The desktop has no backup
 * service, so [Backup.Excluded] and [AppDirectories.excludeFromBackup] are no-ops.
 *
 * @param temporaryDirectory defaults to the `java.io.tmpdir` system property; `/tmp` when [files] reads POSIX
 * paths and that property is not one (the in-memory file system of `kmptoolkit-files-testing` on a Windows host).
 * @throws IllegalArgumentException when a directory is not absolute in the path syntax [files] reads.
 * @since 5.0.0
 */
public fun createAppDirectories(
    filesDirectory: String,
    cacheDirectory: String = filesDirectory,
    temporaryDirectory: String = System.getProperty("java.io.tmpdir"),
    files: FileAccess = createFileAccess(),
): AppDirectories {
    val rules: PathRules = pathRulesOf(files)
    val temporary: String = if (rules === PathRules.Posix && !rules.isAbsolute(temporaryDirectory) &&
        temporaryDirectory == System.getProperty("java.io.tmpdir")
    ) {
        "/tmp"
    } else {
        temporaryDirectory
    }
    require(rules.isAbsolute(filesDirectory)) { "filesDirectory must be absolute: $filesDirectory" }
    require(rules.isAbsolute(cacheDirectory)) { "cacheDirectory must be absolute: $cacheDirectory" }
    require(rules.isAbsolute(temporary)) { "temporaryDirectory must be absolute: $temporary" }
    return AppDirectoriesImpl(
        files = files,
        rootPaths = { root: AppRoot ->
            when (root) {
                AppRoot.Files, AppRoot.NoBackup -> filesDirectory
                AppRoot.Cache -> cacheDirectory
                AppRoot.Temporary -> temporary
            }
        },
        support = { BackupSupport.NotBackedUp },
        exclude = { FileResult.Success(Unit) },
    )
}
