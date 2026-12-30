package io.github.jamal_wia.kmptoolkit.files.internal

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileKind
import io.github.jamal_wia.kmptoolkit.files.FileMetadata
import io.github.jamal_wia.kmptoolkit.files.FileProtection
import io.github.jamal_wia.kmptoolkit.files.hostUsesWindowsPaths
import io.github.jamal_wia.kmptoolkit.files.spi.FileOpException
import io.github.jamal_wia.kmptoolkit.files.spi.FileSystemOps
import io.github.jamal_wia.kmptoolkit.files.spi.ReadableFile
import io.github.jamal_wia.kmptoolkit.files.spi.WritableFile
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.ClosedByInterruptException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute

private const val WRITE_SLICE_BYTES: Int = 64 * 1024

/**
 * `ExtendedOpenOption.NOSHARE_DELETE`, looked up by name: `com.sun.nio.file` is absent on Android and in a runtime
 * image without the `jdk.unsupported` module.
 */
internal val noShareDelete: OpenOption? by lazy {
    try {
        Class.forName("com.sun.nio.file.ExtendedOpenOption").enumConstants
            ?.firstOrNull { (it as Enum<*>).name == "NOSHARE_DELETE" } as? OpenOption
    } catch (_: ClassNotFoundException) {
        null
    }
}

/**
 * The pauses between the tries of a rename that Windows refuses with access-denied: 1, 2, 4, 8, 16, 32 ms and then
 * 40 times 50 ms, 46 pauses and 47 tries in all, about 2.06 s. A reader that reopens the file without a pause
 * (an indexer, an antivirus scanner, a polling loop) leaves the file for only a moment each time, so a budget of a
 * few hundred milliseconds ran out under load while the file was free again a moment later.
 */
internal val WINDOWS_RENAME_BACKOFF_MILLIS: LongArray =
    LongArray(6) { 1L shl it } + LongArray(40) { 50L }

/**
 * [FileSystemOps] over java.nio.file: the desktop JVM always, Android from API 26.
 *
 * `NioFileSystemOps(applyOwnerOnly = false)` ignores the `ownerOnly` request of [createNew] and [createDirectory]:
 * Android, whose app sandbox already hides the files.
 */
@OptIn(ToolkitInternalApi::class)
internal class NioFileSystemOps(
    private val ownerOnlyAttributes: OwnerOnlyAttributes,
    /** The platform's atomic move; a test replaces it to script access-denied answers. */
    private val atomicMove: (Path, Path) -> Unit = { from: Path, to: Path ->
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
        Unit
    },
    /** The pause between rename retries; a test replaces it to run the retry loop without waiting. */
    private val pause: (Long) -> Unit = { millis: Long -> Thread.sleep(millis) },
    override val windowsPaths: Boolean = hostUsesWindowsPaths,
) : FileSystemOps {

    constructor(applyOwnerOnly: Boolean = true) : this(OwnerOnlyAttributes(applyOwnerOnly))

    internal companion object {
        /** Shared by every FileAccess of the process; used only by ops with Windows path syntax. */
        val gate: PathAccessGate = PathAccessGate()

        /** Keeps a listing apart from the renames into or out of its directory; same users as [gate]. */
        val directoryGate: PathAccessGate = PathAccessGate()

        private val NO_ATTRIBUTES: Array<FileAttribute<*>> = emptyArray()
    }

    override fun nowMillis(): Long = System.currentTimeMillis()

    private fun pathOf(path: String): Path =
        try {
            java.nio.file.Paths.get(path)
        } catch (e: Exception) {
            throw FileOpException(mapNioError(e, path))
        }

    override fun metadata(path: String, followLinks: Boolean): FileMetadata? {
        val p: Path = pathOf(path)
        // A name being replaced or removed can look absent or refuse the query for a moment (Windows only).
        val permit: PathAccessGate.Permit? = if (windowsPaths) gate.shared(path, interruptible = false) else null
        try {
            return query(p, path, followLinks)
        } finally {
            permit?.release()
        }
    }

    private fun query(p: Path, path: String, followLinks: Boolean): FileMetadata? {
        val attributes: BasicFileAttributes = try {
            if (followLinks) {
                Files.readAttributes(p, BasicFileAttributes::class.java)
            } else {
                Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }
        } catch (e: NoSuchFileException) {
            return null
        } catch (e: FileSystemException) {
            // ENOTDIR on a parent surfaces as a plain FileSystemException.
            if ((e.reason ?: "").lowercase().contains("not a directory")) return null
            throw FileOpException(mapNioError(e, path))
        } catch (e: Exception) {
            throw FileOpException(mapNioError(e, path))
        }
        val kind: FileKind = when {
            attributes.isRegularFile -> FileKind.RegularFile
            attributes.isDirectory -> FileKind.Directory
            attributes.isSymbolicLink -> FileKind.SymbolicLink
            else -> FileKind.Other
        }
        return FileMetadata(
            kind = kind,
            sizeBytes = if (kind == FileKind.RegularFile) attributes.size() else 0L,
            lastModifiedMillis = attributes.lastModifiedTime()?.toMillis(),
        )
    }

    override fun list(directory: String): List<String>? {
        val p: Path = pathOf(directory)
        val permit: PathAccessGate.Permit? =
            if (windowsPaths) directoryGate.exclusive(directory, interruptible = false) else null
        try {
            return entriesOf(p, directory)
        } finally {
            permit?.release()
        }
    }

    private fun entriesOf(p: Path, directory: String): List<String>? {
        val names: MutableList<String> = mutableListOf()
        try {
            Files.newDirectoryStream(p).use { stream ->
                for (entry: Path in stream) names += entry.fileName.toString()
            }
        } catch (e: NoSuchFileException) {
            // Windows answers "path not found" for a path below a regular file, which is not an absent directory.
            if (windowsPaths && isBelowNonDirectory(p)) throw FileOpException(FileError.NotADirectory(directory))
            return null
        } catch (e: FileOpException) {
            throw e
        } catch (e: Exception) {
            throw failure(e, directory, p)
        }
        return names
    }

    override fun createDirectory(path: String, ownerOnly: Boolean) {
        val p: Path = pathOf(path)
        // The attribute goes to the creating call. A refusal (UnsupportedOperationException, FileError.Unsupported) fails
        // closed: no retry without the attribute, which could only create the directory with wider access.
        val attributes: Array<FileAttribute<*>> = if (ownerOnly) ownerOnlyAttributes.forDirectory(p) else NO_ATTRIBUTES
        refined(path, p) { Files.createDirectory(p, *attributes) }
    }

    override fun createNew(path: String, protection: FileProtection, ownerOnly: Boolean): WritableFile {
        val p: Path = pathOf(path)
        val options: MutableSet<OpenOption> = mutableSetOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        // The file may stay open as a FileWriter: the same sharing as openForWrite.
        if (windowsPaths) noShareDelete?.let { options += it }
        // Same as createDirectory: the attribute goes to the creating call and a refusal is never retried without it.
        val attributes: Array<FileAttribute<*>> = if (ownerOnly) ownerOnlyAttributes.forFile(p) else NO_ATTRIBUTES
        val channel: FileChannel = refined(path, p) { FileChannel.open(p, options, *attributes) }
        return NioWritableFile(channel, path)
    }

    override fun openForWrite(path: String): WritableFile {
        val p: Path = pathOf(path)
        val options: MutableSet<OpenOption> = mutableSetOf(StandardOpenOption.WRITE)
        // Without FILE_SHARE_DELETE a replace, move or delete of the open file fails instead of depending on the
        // Windows version and volume what happens to the name.
        if (windowsPaths) noShareDelete?.let { options += it }
        // The permit covers the open only: an open writer is documented to refuse a replace, move or delete.
        val permit: PathAccessGate.Permit? = if (windowsPaths) gate.shared(path, interruptible = false) else null
        val channel: FileChannel = try {
            opening(path, p) { FileChannel.open(p, options) }
        } finally {
            permit?.release()
        }
        return NioWritableFile(channel, path)
    }

    override fun openForRead(path: String): ReadableFile {
        val p: Path = pathOf(path)
        // A reader of this library never blocks a replace of the same path inside the process (Windows only).
        val permit: PathAccessGate.Permit? = if (windowsPaths) {
            try {
                gate.shared(path)
            } catch (interrupted: InterruptedException) {
                throw interruptedWait(path)
            }
        } else {
            null
        }
        val channel: FileChannel = try {
            opening(path, p) { FileChannel.open(p, StandardOpenOption.READ) }
        } catch (t: Throwable) {
            permit?.release()
            throw t
        }
        return NioReadableFile(channel, path, permit)
    }

    override fun rename(from: String, to: String) {
        val source: Path = pathOf(from)
        val target: Path = pathOf(to)
        var permit: PathAccessGate.Permit? = null
        var directories: PathAccessGate.Permit? = null
        try {
            if (windowsPaths) {
                try {
                    permit = gate.exclusive(from, to)
                    val parents: List<String> = listOfNotNull(source.parent?.toString(), target.parent?.toString())
                    directories = directoryGate.shared(*parents.toTypedArray())
                } catch (interrupted: InterruptedException) {
                    // Same as an interrupted retry sleep below.
                    throw interruptedWait(to)
                }
                // Windows would replace a file by a directory; every other platform refuses that.
                if (isRealDirectory(source) && Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !isRealDirectory(target)) {
                    throw FileOpException(FileError.NotADirectory(to))
                }
            }
            moveWithRetries(source, target, from, to)
        } finally {
            directories?.release()
            permit?.release()
        }
    }

    private fun moveWithRetries(source: Path, target: Path, from: String, to: String) {
        var attempt: Int = 0
        while (true) {
            try {
                atomicMove(source, target)
                return
            } catch (e: AccessDeniedException) {
                // A reader, an indexer or an antivirus holds the target without FILE_SHARE_DELETE: only on Windows
                // and only for this exception the move is retried; never remove-then-move.
                if (windowsPaths) {
                    // Refusals no retry can change: Windows answers access-denied for a directory at the target.
                    directoryRefusal(source, target, to)?.let { throw FileOpException(it) }
                }
                if (!windowsPaths || attempt >= WINDOWS_RENAME_BACKOFF_MILLIS.size) {
                    throw FileOpException(FileError.AccessDenied(to))
                }
                try {
                    pause(WINDOWS_RENAME_BACKOFF_MILLIS[attempt])
                } catch (interrupted: InterruptedException) {
                    throw interruptedWait(to)
                }
                attempt++
            } catch (e: Exception) {
                val error: FileError = mapNioError(e, from, also = listOf(to))
                throw FileOpException(belowNonDirectory(error, from, target, source))
            }
        }
    }

    /**
     * A wait at the Windows gate or between rename retries that was interrupted: the same answer as an interrupted
     * channel call elsewhere, and the thread keeps its interrupt flag.
     */
    private fun interruptedWait(path: String): FileOpException {
        Thread.currentThread().interrupt()
        return FileOpException(FileError.Io(path, null, ClosedByInterruptException()))
    }

    /** What an access-denied rename onto a directory, or a link to one, means; `null` when [target] is neither. */
    private fun directoryRefusal(source: Path, target: Path, to: String): FileError? = when {
        isRealDirectory(target) ->
            if (isRealDirectory(source) && hasEntries(target)) FileError.DirectoryNotEmpty(to) else FileError.IsADirectory(to)
        // A symbolic link to a directory is a directory entry to Windows: no rename can replace it. A junction never
        // gets here: the JDK reports it as a directory, so it took the first branch.
        Files.isDirectory(target) -> FileError.Unsupported(to)
        else -> null
    }

    private fun isRealDirectory(path: Path): Boolean = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)

    private fun hasEntries(directory: Path): Boolean = try {
        Files.newDirectoryStream(directory).use { it.iterator().hasNext() }
    } catch (_: Exception) {
        false
    }

    /** Whether the nearest existing ancestor of [path] is something other than a directory. */
    private fun isBelowNonDirectory(path: Path): Boolean {
        var ancestor: Path? = path.parent
        while (ancestor != null) {
            val attributes: BasicFileAttributes? = try {
                Files.readAttributes(ancestor, BasicFileAttributes::class.java)
            } catch (_: Exception) {
                null
            }
            if (attributes != null) return !attributes.isDirectory
            ancestor = ancestor.parent
        }
        return false
    }

    /**
     * Windows has no "not a directory" answer: a path below a regular file is "path not found" or an untyped
     * "invalid parameter". Turns such an [error] into [FileError.NotADirectory] after the fact, by the file system.
     */
    private fun belowNonDirectory(error: FileError, path: String, vararg named: Path): FileError =
        if (windowsPaths && (error is FileError.NotFound || error is FileError.Io) && named.any(::isBelowNonDirectory)) {
            FileError.NotADirectory(path)
        } else {
            error
        }

    private fun failure(e: Exception, path: String, p: Path): FileOpException =
        e as? FileOpException ?: FileOpException(belowNonDirectory(mapNioError(e, path), path, p))

    private inline fun <T> refined(path: String, p: Path, block: () -> T): T =
        try {
            block()
        } catch (e: Exception) {
            throw failure(e, path, p)
        }

    /** [refined] for an open of an existing file: Windows refuses to open a directory as access-denied. */
    private inline fun <T> opening(path: String, p: Path, block: () -> T): T =
        try {
            refined(path, p, block)
        } catch (e: FileOpException) {
            if (windowsPaths && e.error is FileError.AccessDenied && Files.isDirectory(p)) {
                throw FileOpException(FileError.IsADirectory(path))
            }
            throw e
        }

    override fun link(existing: String, newPath: String) {
        val source: Path = pathOf(existing)
        val target: Path = pathOf(newPath)
        // A name being removed or replaced refuses a link to or from it (Windows only).
        val permit: PathAccessGate.Permit? =
            if (windowsPaths) gate.exclusive(existing, newPath, interruptible = false) else null
        try {
            Files.createLink(target, source)
        } catch (e: FileOpException) {
            throw e
        } catch (e: Exception) {
            val error: FileError = classifyLinkFailure(
                e,
                newPath,
                sourceStore = { Files.getFileStore(source) },
                targetStore = { Files.getFileStore(target.parent) },
                also = listOf(existing),
            )
            throw FileOpException(belowNonDirectory(error, newPath, target, source))
        } finally {
            permit?.release()
        }
    }

    override fun remove(path: String) {
        val p: Path = pathOf(path)
        // A file being removed refuses a new open and a stat for a moment (Windows only): wait for the readers.
        val permit: PathAccessGate.Permit? = if (windowsPaths) gate.exclusive(path, interruptible = false) else null
        try {
            refined(path, p) { Files.delete(p) }
        } finally {
            permit?.release()
        }
    }

    override fun syncDirectory(directory: String, full: Boolean) {
        // A directory cannot be opened on Windows; NTFS journals the rename.
        if (windowsPaths) return
        val p: Path = pathOf(directory)
        nio(directory) { FileChannel.open(p, StandardOpenOption.READ).use { it.force(true) } }
    }

    override fun usableSpace(path: String): Long? = try {
        File(path).usableSpace
    } catch (_: Exception) {
        null
    }
}

@OptIn(ToolkitInternalApi::class)
private class NioWritableFile(private val channel: FileChannel, private val path: String) : WritableFile {
    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        nio(path, namesEntry = false) {
            val buffer: ByteBuffer = ByteBuffer.wrap(bytes, offset, length)
            while (buffer.hasRemaining()) channel.write(buffer)
        }
    }

    override fun writeAt(position: Long, bytes: ByteArray, offset: Int, length: Int) {
        nio(path, namesEntry = false) {
            var done: Int = 0
            while (done < length) {
                // In slices: the JDK keeps a temporary direct buffer as large as the largest write of each thread.
                val buffer: ByteBuffer = ByteBuffer.wrap(bytes, offset + done, minOf(length - done, WRITE_SLICE_BYTES))
                done += channel.write(buffer, position + done)
            }
        }
    }

    override fun size(): Long = nio(path, namesEntry = false) { channel.size() }

    override fun sync(full: Boolean) {
        nio(path, namesEntry = false) { channel.force(true) }
    }

    override fun close() {
        nio(path, namesEntry = false) { channel.close() }
    }
}

@OptIn(ToolkitInternalApi::class)
private class NioReadableFile(
    private val channel: FileChannel,
    private val path: String,
    private val permit: PathAccessGate.Permit?,
) : ReadableFile {
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        nio(path, namesEntry = false) { channel.read(ByteBuffer.wrap(buffer, offset, length)) }

    override fun close() {
        try {
            nio(path, namesEntry = false) { channel.close() }
        } finally {
            permit?.release()
        }
    }
}
