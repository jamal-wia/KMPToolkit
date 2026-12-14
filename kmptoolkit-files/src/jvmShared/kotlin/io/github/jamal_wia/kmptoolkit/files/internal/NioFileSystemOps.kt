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

private val WINDOWS_RENAME_BACKOFF_MILLIS: LongArray = longArrayOf(1, 2, 4, 8, 16, 32, 50, 50, 50)

/**
 * [FileSystemOps] over java.nio.file: the desktop JVM always, Android from API 26.
 *
 * `NioFileSystemOps(applyOwnerOnly = false)` ignores the `ownerOnly` request of [createNew] and [createDirectory]:
 * Android, whose app sandbox already hides the files.
 */
@OptIn(ToolkitInternalApi::class)
internal class NioFileSystemOps(private val ownerOnlyAttributes: OwnerOnlyAttributes) : FileSystemOps {

    constructor(applyOwnerOnly: Boolean = true) : this(OwnerOnlyAttributes(applyOwnerOnly))

    override val windowsPaths: Boolean = hostUsesWindowsPaths

    internal companion object {
        /** Shared by every FileAccess of the process; used only by ops with Windows path syntax. */
        val gate: PathAccessGate = PathAccessGate()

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
        val names: MutableList<String> = mutableListOf()
        try {
            Files.newDirectoryStream(p).use { stream ->
                for (entry: Path in stream) names += entry.fileName.toString()
            }
        } catch (e: NoSuchFileException) {
            return null
        } catch (e: FileOpException) {
            throw e
        } catch (e: Exception) {
            throw FileOpException(mapNioError(e, directory))
        }
        return names
    }

    override fun createDirectory(path: String, ownerOnly: Boolean) {
        val p: Path = pathOf(path)
        // The attribute goes to the creating call. A refusal (UnsupportedOperationException, FileError.Unsupported) fails
        // closed: no retry without the attribute, which could only create the directory with wider access.
        val attributes: Array<FileAttribute<*>> = if (ownerOnly) ownerOnlyAttributes.forDirectory(p) else NO_ATTRIBUTES
        nio(path) { Files.createDirectory(p, *attributes) }
    }

    override fun createNew(path: String, protection: FileProtection, ownerOnly: Boolean): WritableFile {
        val p: Path = pathOf(path)
        val options: MutableSet<OpenOption> = mutableSetOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        // The file may stay open as a FileWriter: the same sharing as openForWrite.
        if (windowsPaths) noShareDelete?.let { options += it }
        // Same as createDirectory: the attribute goes to the creating call and a refusal is never retried without it.
        val attributes: Array<FileAttribute<*>> = if (ownerOnly) ownerOnlyAttributes.forFile(p) else NO_ATTRIBUTES
        val channel: FileChannel = nio(path) { FileChannel.open(p, options, *attributes) }
        return NioWritableFile(channel, path)
    }

    override fun openForWrite(path: String): WritableFile {
        val p: Path = pathOf(path)
        val options: MutableSet<OpenOption> = mutableSetOf(StandardOpenOption.WRITE)
        // Without FILE_SHARE_DELETE a replace, move or delete of the open file fails instead of depending on the
        // Windows version and volume what happens to the name.
        if (windowsPaths) noShareDelete?.let { options += it }
        val channel: FileChannel = nio(path) { FileChannel.open(p, options) }
        return NioWritableFile(channel, path)
    }

    override fun openForRead(path: String): ReadableFile {
        val p: Path = pathOf(path)
        // A reader of this library never blocks a replace of the same path inside the process (Windows only).
        val permit: PathAccessGate.Permit? = if (windowsPaths) {
            try {
                gate.shared(path)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw FileOpException(FileError.AccessDenied(path))
            }
        } else {
            null
        }
        val channel: FileChannel = try {
            nio(path) { FileChannel.open(p, StandardOpenOption.READ) }
        } catch (t: Throwable) {
            permit?.release()
            throw t
        }
        return NioReadableFile(channel, path, permit)
    }

    override fun rename(from: String, to: String) {
        val source: Path = pathOf(from)
        val target: Path = pathOf(to)
        val permit: PathAccessGate.Permit? = if (windowsPaths) {
            try {
                gate.exclusive(from, to)
            } catch (interrupted: InterruptedException) {
                // Same as an interrupted retry sleep below.
                Thread.currentThread().interrupt()
                throw FileOpException(FileError.AccessDenied(to))
            }
        } else {
            null
        }
        try {
            moveWithRetries(source, target, from, to)
        } finally {
            permit?.release()
        }
    }

    private fun moveWithRetries(source: Path, target: Path, from: String, to: String) {
        var attempt: Int = 0
        while (true) {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
                return
            } catch (e: AccessDeniedException) {
                // A reader, an indexer or an antivirus holds the target without FILE_SHARE_DELETE: only on Windows
                // and only for this exception the move is retried; never remove-then-move.
                if (!windowsPaths || attempt >= WINDOWS_RENAME_BACKOFF_MILLIS.size) {
                    throw FileOpException(FileError.AccessDenied(to))
                }
                try {
                    Thread.sleep(WINDOWS_RENAME_BACKOFF_MILLIS[attempt])
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw FileOpException(FileError.AccessDenied(to))
                }
                attempt++
            } catch (e: Exception) {
                throw FileOpException(mapNioError(e, from, also = listOf(to)))
            }
        }
    }

    override fun link(existing: String, newPath: String) {
        val source: Path = pathOf(existing)
        val target: Path = pathOf(newPath)
        try {
            Files.createLink(target, source)
        } catch (e: FileOpException) {
            throw e
        } catch (e: Exception) {
            throw FileOpException(
                classifyLinkFailure(
                    e,
                    newPath,
                    sourceStore = { Files.getFileStore(source) },
                    targetStore = { Files.getFileStore(target.parent) },
                    also = listOf(existing),
                ),
            )
        }
    }

    override fun remove(path: String) {
        val p: Path = pathOf(path)
        nio(path) { Files.delete(p) }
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
