package io.github.jamal_wia.kmptoolkit.testsupport

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.UserPrincipal

/**
 * `java.io.File` based test helpers that behave sensibly on both POSIX and Windows hosts: permission
 * changes that work where the file system supports them and skip the test (never silently pass it)
 * where it does not.
 *
 * Available to Android host tests and JVM tests, not to common or iOS tests.
 *
 * @since 5.0.0
 */
public object TestFs {

    /**
     * Makes [dir] refuse the creation of files in it, and returns the restorer (call it in `finally`
     * or `@AfterTest`; closing twice is harmless).
     *
     * POSIX: removes the write bits, which also blocks sub-directories and deleting entries.
     * Windows: an ACL DENY entry (add file, add sub-directory, write data, append data, delete child)
     * for the current user. Measured on Windows 11: that blocks creating a file, but NOT creating a
     * sub-directory, and a file that already exists can still be deleted (the file grants DELETE
     * itself). Where neither mechanism is supported the running test is skipped. Running as a
     * super-user defeats the POSIX mechanism: detect that with a control folder you restrict
     * yourself (not with the helper under test, or a broken helper would turn into a silent skip), and skip
     * only then, as the tests of this module do. On Windows never skip for that reason: an ACL DENY also
     * binds administrators.
     */
    public fun makeUnwritable(dir: File): AutoCloseable {
        require(dir.isDirectory) { "Not a directory: $dir" }
        return restrict(
            target = dir,
            posixRemove = setOf(
                // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests, and it falls back to the Windows ACL where that differs
                PosixFilePermission.OWNER_WRITE,
                // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests, and it falls back to the Windows ACL where that differs
                PosixFilePermission.GROUP_WRITE,
                // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests, and it falls back to the Windows ACL where that differs
                PosixFilePermission.OTHERS_WRITE,
            ),
            aclDeny = setOf(
                AclEntryPermission.ADD_FILE,
                AclEntryPermission.ADD_SUBDIRECTORY,
                AclEntryPermission.WRITE_DATA,
                AclEntryPermission.APPEND_DATA,
                AclEntryPermission.DELETE_CHILD,
            ),
        )
    }

    /**
     * Makes [file] (or a directory's listing) unreadable and returns the restorer; see [makeUnwritable]
     * for the mechanism and the limits. One more on Windows: a process with the backup privilege enabled (an
     * administrator's ssh session) still lists a directory denied this way.
     */
    public fun makeUnreadable(file: File): AutoCloseable {
        require(file.exists()) { "No such file: $file" }
        return restrict(
            target = file,
            posixRemove = setOf(
                // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests, and it falls back to the Windows ACL where that differs
                PosixFilePermission.OWNER_READ,
                // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests, and it falls back to the Windows ACL where that differs
                PosixFilePermission.GROUP_READ,
                // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests, and it falls back to the Windows ACL where that differs
                PosixFilePermission.OTHERS_READ,
            ),
            aclDeny = setOf(AclEntryPermission.READ_DATA),
        )
    }

    /**
     * Makes the files that are in [dir] or below it now impossible to delete, replace or move away with their folder, and returns the restorer. POSIX:
     * [makeUnwritable]. Windows: an ACL on the directory does not protect a file that grants DELETE itself, so
     * each file is held open without delete sharing until the restorer is closed.
     *
     * @since 8.0.0
     */
    public fun makeUndeletable(dir: File): AutoCloseable {
        if (TestHost.pathSyntax == PathSyntax.POSIX) return makeUnwritable(dir)
        // Reflection: com.sun.nio.file is not part of the Android compile classpath.
        val noShareDelete: OpenOption = Class.forName("com.sun.nio.file.ExtendedOpenOption").enumConstants!!
            .first { (it as Enum<*>).name == "NOSHARE_DELETE" } as OpenOption
        val held: List<FileChannel> = dir.walkTopDown().filter { it.isFile }.toList()
            .map { FileChannel.open(it.toPath(), StandardOpenOption.READ, noShareDelete) }
        check(held.isNotEmpty()) { "No file to protect in $dir" }
        return AutoCloseable { held.forEach(FileChannel::close) }
    }

    /**
     * True when only the owner can use [file]: on a POSIX host the mode is exactly `rw-------` (`rwx------`
     * for a directory); on a host with access control lists every entry allows, and names the current user
     * or SYSTEM only. A file system with neither view fails the test.
     *
     * @since 8.0.0
     */
    public fun isOwnerOnly(file: File): Boolean {
        val path: Path = file.toPath()
        // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests, and it falls back to the Windows ACL where that differs
        val posix: PosixFileAttributeView? = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
        if (posix != null) {
            // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests
            val expected: MutableSet<PosixFilePermission> = mutableSetOf(
                // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests
                PosixFilePermission.OWNER_READ,
                // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests
                PosixFilePermission.OWNER_WRITE,
            )
            // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests
            if (file.isDirectory) expected += PosixFilePermission.OWNER_EXECUTE
            // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests
            return posix.readAttributes().permissions() == expected
        }
        val acl: AclFileAttributeView = requireNotNull(Files.getFileAttributeView(path, AclFileAttributeView::class.java)) {
            "the file system supports neither POSIX permissions nor ACLs for $file"
        }
        val lookup = path.fileSystem.userPrincipalLookupService
        val owners: Set<UserPrincipal> = setOf(
            lookup.lookupPrincipalByName(System.getProperty("user.name")),
            runCatching { lookup.lookupPrincipalByName("NT AUTHORITY\\SYSTEM") }
                .getOrElse { lookup.lookupPrincipalByName("SYSTEM") },
        )
        val entries: List<AclEntry> = acl.acl
        return entries.isNotEmpty() && entries.all { it.type() == AclEntryType.ALLOW && it.principal() in owners }
    }

    /**
     * Gives others access to [file] the way an outsider would (POSIX: group and other read bits; ACL: an
     * entry allowing another account to read), so that [isOwnerOnly] is false afterwards.
     *
     * @since 8.0.0
     */
    public fun widenAccess(file: File) {
        val path: Path = file.toPath()
        // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests, and it falls back to the Windows ACL where that differs
        val posix: PosixFileAttributeView? = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
        if (posix != null) {
            posix.setPermissions(
                // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests
                posix.readAttributes().permissions() + PosixFilePermission.GROUP_READ + PosixFilePermission.OTHERS_READ,
            )
            return
        }
        val acl: AclFileAttributeView = requireNotNull(Files.getFileAttributeView(path, AclFileAttributeView::class.java)) {
            "the file system supports neither POSIX permissions nor ACLs for $file"
        }
        // Account names are localised, so "Everyone" cannot be looked up: the owner of the system directory is an
        // account that is neither the current user nor SYSTEM, which is what an outsider is here.
        val outsider: UserPrincipal = Files.getOwner(File(System.getenv("SystemRoot")).toPath())
        acl.acl = acl.acl + AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(outsider)
            .setPermissions(AclEntryPermission.READ_DATA)
            .build()
    }

    /**
     * A number that grows when the process leaks open files, for a before/after comparison. POSIX: the
     * process descriptor count ([openDescriptorCount], which also sees sockets). Windows has no such count:
     * there it is the number of files under [directories] that somebody still holds open, found by asking
     * for each one exclusively, so a handle outside those directories and a second handle of the same file
     * are not counted.
     *
     * @since 8.0.0
     */
    public fun openHandles(vararg directories: File): Long {
        if (TestHost.pathSyntax == PathSyntax.POSIX) return requireOpenDescriptorCount()
        // Reflection: com.sun.nio.file is not part of the Android compile classpath.
        val exclusive: Array<OpenOption> = Class.forName("com.sun.nio.file.ExtendedOpenOption").enumConstants!!
            .filter { (it as Enum<*>).name.startsWith("NOSHARE_") }
            .map { it as OpenOption }
            .plus(StandardOpenOption.READ)
            .toTypedArray()
        return directories.asSequence()
            .flatMap { it.walkTopDown().asSequence() }
            .filter { it.isFile }
            .count { file ->
                try {
                    FileChannel.open(file.toPath(), *exclusive).close()
                    false
                } catch (_: FileSystemException) {
                    file.exists()
                }
            }.toLong()
    }

    /**
     * The number of file descriptors this process has open, or `null` when the host cannot say (Windows,
     * or a JVM without the Unix management bean and without `/proc/self/fd` or `/dev/fd`). A test that
     * needs the count calls `assumeTrue(count != null)`.
     */
    public fun openDescriptorCount(): Long? {
        if (TestHost.pathSyntax == PathSyntax.WINDOWS) return null
        fromManagementBean()?.let { return it }
        // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests, and it falls back to the Windows ACL where that differs
        for (directory: String in listOf("/proc/self/fd", "/dev/fd")) {
            File(directory).list()?.let { return it.size.toLong() }
        }
        return null
    }

    /**
     * [openDescriptorCount] for a test that needs the number: skips the running test on a host that is
     * known not to count descriptors (Windows) and FAILS on any other host, where a count that cannot
     * be read is a broken environment, not a reason to skip a leak test silently.
     *
     * @since 5.0.0
     */
    public fun requireOpenDescriptorCount(): Long {
        val count: Long? = openDescriptorCount()
        if (count != null) return count
        if (TestHost.pathSyntax == PathSyntax.WINDOWS) {
            hostAssume(false, "this host cannot count open file descriptors")
        }
        throw AssertionError("the open descriptor count could not be read on a POSIX host (no management bean, no /proc/self/fd, no /dev/fd)")
    }

    private fun restrict(
        target: File,
        // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests, and it falls back to the Windows ACL where that differs
        posixRemove: Set<PosixFilePermission>,
        aclDeny: Set<AclEntryPermission>,
    ): AutoCloseable {
        val path: Path = target.toPath()

        val posix: PosixFileAttributeView? = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
        if (posix != null) {
            // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests, and it falls back to the Windows ACL where that differs
            val original: Set<PosixFilePermission> = posix.readAttributes().permissions()
            posix.setPermissions(original - posixRemove)
            return AutoCloseable { if (Files.exists(path)) posix.setPermissions(original) }
        }

        val acl: AclFileAttributeView? = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
        if (acl != null) {
            val user: String? = System.getProperty("user.name")
            val principal: UserPrincipal? = runCatching { path.fileSystem.userPrincipalLookupService.lookupPrincipalByName(user) }
                .getOrNull()
            if (principal != null) {
                val original: List<AclEntry> = acl.acl
                val deny: AclEntry = AclEntry.newBuilder()
                    .setType(AclEntryType.DENY)
                    .setPrincipal(principal)
                    .setPermissions(aclDeny)
                    .build()
                acl.acl = listOf(deny) + original
                return AutoCloseable { if (Files.exists(path)) acl.acl = original }
            }
        }

        hostAssume(false, "the file system supports neither POSIX permissions nor ACLs for $target")
        error("unreachable: the assumption above skips the test")
    }

    private fun fromManagementBean(): Long? = try {
        val bean: Any? = Class.forName("java.lang.management.ManagementFactory")
            .getMethod("getOperatingSystemMXBean")
            .invoke(null)
        // path-hygiene-ignore: PH2 TestFs is the one place that wraps the POSIX file API for tests, and it falls back to the Windows ACL where that differs
        val unix: Class<*> = Class.forName("com.sun.management.UnixOperatingSystemMXBean")
        if (unix.isInstance(bean)) unix.getMethod("getOpenFileDescriptorCount").invoke(bean) as Long else null
    } catch (_: Throwable) {
        null
    }
}
