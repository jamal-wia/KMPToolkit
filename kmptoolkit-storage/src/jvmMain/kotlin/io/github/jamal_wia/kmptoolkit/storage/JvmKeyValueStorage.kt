package io.github.jamal_wia.kmptoolkit.storage

import io.github.jamal_wia.kmptoolkit.files.CaseFolding
import io.github.jamal_wia.kmptoolkit.files.Durability
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.FileAccessConfig
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileNames
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.KeyedMutex
import io.github.jamal_wia.kmptoolkit.files.PathKey
import io.github.jamal_wia.kmptoolkit.files.WriteOptions
import io.github.jamal_wia.kmptoolkit.files.createFileAccess
import io.github.jamal_wia.kmptoolkit.storage.internal.desktop.CrossProcessLock
import io.github.jamal_wia.kmptoolkit.storage.internal.desktop.InterruptHygiene
import io.github.jamal_wia.kmptoolkit.storage.internal.desktop.Jca
import io.github.jamal_wia.kmptoolkit.storage.internal.desktop.JcaFailure
import io.github.jamal_wia.kmptoolkit.storage.internal.desktop.LockAcquisition
import io.github.jamal_wia.kmptoolkit.storage.internal.desktop.StoreReadGate
import io.github.jamal_wia.kmptoolkit.storage.internal.desktop.refuseUnlessRegularOrAbsent
import io.github.jamal_wia.kmptoolkit.storage.internal.desktop.withStoreContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.channels.ClosedByInterruptException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.Properties
import java.util.concurrent.TimeoutException
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * [KeyValueStorage] over a single properties file.
 *
 * Every operation reads the file afresh rather than caching it, so two instances over the same file
 * never disagree, and every write rewrites the whole file through a temporary sibling, flushed to the
 * device, and an atomic rename. That is the right trade for what this module is for — a handful of
 * small values — and it is what makes a write durable when the call returns. The write is
 * `kmptoolkit-files`' `writeAtomically`; when the file system refuses the atomic rename the write
 * fails instead of replacing the file non-atomically.
 *
 * Nothing throws: an unreadable or corrupted file, a path the file system rejects, and a denied
 * security check all arrive as [StorageError.OperationFailed]. A file that cannot be parsed,
 * including one that is not valid UTF-8, fails every operation on it, writes included, and is never
 * replaced: its other values may still be recoverable by hand. [KeyValueStorage.clear] is the way out.
 *
 * The file I/O runs on [dispatcher], never on the caller's thread.
 *
 * The file, its temporary siblings and the lock file are readable and writable by their owner only (POSIX 0600; on
 * Windows an ACL for the owner and SYSTEM), from the moment they exist; a directory this store creates is 0700 and an
 * existing directory is never changed. A volume without permissions (FAT, exFAT) ignores the request. On macOS the mode is
 * the whole guarantee: an extended ACL entry that the parent directory marks inheritable is still inherited by every new
 * file and directory (the JDK cannot clear it), so keep the directory under a parent without such entries.
 *
 * Writes are serialized across processes too: after the in-process lock, a write takes `FileChannel.tryLock` on the
 * separate `<file>.lock` ([CrossProcessLock]), so two app instances or two parallel tools never lose each other's
 * updates. One 10 second budget covers both waits of a write: a write that cannot get both locks in that time fails
 * with [StorageError.Unavailable] and changes nothing, however many writes queue in front of it. On a file system that
 * refuses file locks the write is coordinated within this process only, as before 6.0.0. Reads take no lock of the store:
 * a write publishes only by atomic rename and `clear()` by one unlink, so a read always sees a whole old or a whole new
 * file, and a read never waits behind a write that waits for another process. On Windows, where a file that is open
 * cannot be replaced, the reads and writes of this process also pass a fair in-process read-write gate ([StoreReadGate]):
 * a write is not starved by this process's own readers, and a read waits for a running write for at most 250 ms.
 */
internal class JvmKeyValueStorage(
    private val file: File,
    private val dispatcher: CoroutineDispatcher,
    private val files: FileAccess = createFileAccess(),
    private val crossProcessLock: CrossProcessLock = CrossProcessLock(),
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val readGate: StoreReadGate = StoreReadGate(),
) : KeyValueStorage {

    /**
     * The lock file and the temporary-file prefix of this store. Both are derived from the file name and need SHA-256 only for a
     * very long name (251 and 233 bytes or more). They are computed once here, but a SHA-256 provider that fails (a PKCS#11 token
     * under a FIPS-configured JDK) is an environment problem, so the failure is NOT thrown out of the constructor, and so not out of
     * the factory (every failure of this module is a value): the names stay unknown and every WRITE tries again, answering
     * `OperationFailed` with the provider failure as its cause until the provider works, and then works. Reads need neither name.
     * The value is a pure function of the file name, so a race between two first writes only computes it twice.
     */
    private class Names(val lockFile: File, val tempPrefix: String)

    private val names: MutableStateFlow<Names?> = MutableStateFlow(
        try {
            Names(CrossProcessLock.lockFileOf(file), temporaryPrefixOf(file.name))
        } catch (_: JcaFailure) {
            null
        },
    )

    private fun names(): Names =
        names.value ?: Names(CrossProcessLock.lockFileOf(file), temporaryPrefixOf(file.name)).also { computed: Names -> names.value = computed }

    private val lockFile: File get() = names().lockFile

    /** The prefix of every temporary sibling of this store. */
    private val tempPrefix: String get() = names().tempPrefix

    /**
     * Shared by every instance whose path is the same file on a volume that folds case or Unicode
     * normalization (macOS, Windows), so their read-modify-write cycles never interleave. On a
     * case-sensitive volume two such spellings are two files that share one lock.
     */
    private val lockKey: String = jvmStorageLockKey(file)

    override suspend fun get(key: String): StorageResult<String?> = guarded(StorageOperation.GET, key) {
        load().getProperty(key)
    }

    override suspend fun put(key: String, value: String): StorageResult<Unit> {
        unpairedSurrogateFailure(key, value)?.let { return it }
        return guardedWrite(StorageOperation.PUT, key) {
            val properties: Properties = load()
            properties.setProperty(key, value)
            write(properties)
        }
    }

    override suspend fun remove(key: String): StorageResult<Unit> = guardedWrite(StorageOperation.REMOVE, key) {
        val properties: Properties = load()
        properties.remove(key)
        write(properties)
    }

    override suspend fun clear(): StorageResult<Unit> {
        // A store whose directory does not exist holds nothing: clearing it must not create the directory and a lock file.
        val nothingThere: Boolean = withStoreContext(dispatcher) { file.absoluteFile.parentFile?.isDirectory == false }
        if (nothingThere) return StorageResult.Success(Unit)
        return guardedWrite(StorageOperation.CLEAR, key = null) {
            Files.deleteIfExists(file.toPath())
            // A process killed between creating a temporary file and renaming it leaves that file behind.
            val prefix: String = tempPrefix
            file.absoluteFile.parentFile
                ?.listFiles { sibling -> isLegacyTemporary(sibling.name) || FileNames.isTempName(sibling.name, prefix) }
                ?.forEach { leftover -> Files.deleteIfExists(leftover.toPath()) }
        }
    }

    /**
     * A read: no lock at all. Safe because every writer publishes by atomic rename and `clear()` by one unlink, and
     * [load] opens the file once, so one handle always shows a whole old or a whole new file. A read concurrent with a
     * `clear()` sees the file or no file, both correct; a read issued after a completed write sees that write.
     */
    private suspend inline fun <T> guarded(
        operation: StorageOperation,
        key: String?,
        crossinline block: () -> T,
    ): StorageResult<T> = withStoreContext(dispatcher) { outcome(operation, key, block) }

    /**
     * A write: the in-process lock first, then the cross-process lock on `<file>.lock`, always in that order and
     * released in the opposite one, under ONE budget of [CrossProcessLock.deadline] for both waits (the file lock gets
     * what the in-process wait left). Only the waits are timed, never the block, so a timeout cannot report failure for a
     * write that happened. The only suspension while the in-process lock is held is the bounded, cancellable poll for the
     * file lock; the block itself never suspends. A caller cancelled while waiting holds neither lock afterwards. The file
     * lock is never held by a caller that waits for anything else, so no cycle can form.
     */
    private suspend inline fun <T> guardedWrite(
        operation: StorageOperation,
        key: String?,
        crossinline block: () -> T,
    ): StorageResult<T> = withStoreContext(dispatcher) {
        // The names a write needs (see Names): a provider failure here is this write's OperationFailed, before any lock is taken.
        try {
            names()
        } catch (failure: JcaFailure) {
            return@withStoreContext StorageResult.Failure(StorageError.OperationFailed(operation, key = key, cause = failure))
        }
        val budget: Duration = crossProcessLock.deadline
        val started: ComparableTimeMark = timeSource.markNow()
        LOCKS.withLock(lockKey, budget, onTimeout = { unavailable<T>() }) {
            when (val acquisition: LockAcquisition = crossProcessLock.acquire(lockFile, tempPrefix, budget - started.elapsedNow())) {
                LockAcquisition.TimedOut -> unavailable()
                is LockAcquisition.Failed -> StorageResult.Failure(
                    StorageError.OperationFailed(operation, key = key, cause = acquisition.cause),
                )
                // The file system refuses file locks: coordinate within this process only (the in-process lock is held), as before 6.0.0.
                is LockAcquisition.NotSupported -> outcome(operation, key, block)
                is LockAcquisition.Held -> acquisition.use { outcome(operation, key, block) }
            }
        }
    }

    private fun <T> unavailable(): StorageResult<T> = StorageResult.Failure(
        StorageError.Unavailable(TimeoutException("Another writer held ${lockFile.name} past the wait limit")),
    )

    private inline fun <T> outcome(operation: StorageOperation, key: String?, block: () -> T): StorageResult<T> =
        try {
            StorageResult.Success(block())
        } catch (error: IOException) {
            StorageResult.Failure(StorageError.OperationFailed(operation, key = key, cause = error))
        } catch (error: IllegalArgumentException) {
            // A malformed \uXXXX escape in a hand-edited file, or a name the file system rejects.
            StorageResult.Failure(StorageError.OperationFailed(operation, key = key, cause = error))
        } catch (error: SecurityException) {
            StorageResult.Failure(StorageError.OperationFailed(operation, key = key, cause = error))
        }

    /**
     * The shape 4.x gave this store's temporary sibling (`File.createTempFile`): the file name, 1..20 digits (an
     * unsigned 64-bit number), `.tmp`. Digits only after the full own file name, so a neighbour whose own name merely
     * starts with this one's is never matched.
     */
    private fun isLegacyTemporary(name: String): Boolean {
        if (!name.startsWith(file.name) || !name.endsWith(".tmp")) return false
        val middle: String = name.substring(file.name.length, name.length - ".tmp".length)
        return middle.length in 1..MAX_LEGACY_TEMPORARY_DIGITS && middle.all { it in '0'..'9' }
    }

    private fun load(): Properties = readGate.read(lockKey, ::loadUngated)

    private fun loadUngated(): Properties {
        val properties = Properties()
        // Opened directly, never "isFile, then open": a delete in between (another process's clear()) is simply "no file".
        // Files.newInputStream, not FileInputStream: NIO opens with share-delete, so on Windows an open reader cannot make
        // another process's atomic rename fail.
        val input: java.io.InputStream = try {
            openStore()
        } catch (_: NoSuchFileException) {
            return properties
        }
        // Strict: a byte that is not UTF-8 is an error (a MalformedInputException, an IOException),
        // never a replacement character that the next write would store for good.
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        InputStreamReader(input, decoder).use(properties::load)
        return properties
    }

    /**
     * Windows refuses, for a moment, to open a file that another process or instance is just replacing or deleting
     * ("access denied"), so there the open is tried again after a short pause; a refusal that stays is reported.
     */
    private fun openStore(): java.io.InputStream {
        var attempt = 0
        while (true) {
            try {
                // A named pipe would block this open forever (a lost I/O thread, a held in-process lock): the file must be a regular one.
                refuseUnlessRegularOrAbsent(file.toPath(), "The storage file")
                return Files.newInputStream(file.toPath())
            } catch (denied: AccessDeniedException) {
                // path-hygiene-ignore: PH1 a host fact, not a path: only Windows refuses an open while the file is being replaced
                if (File.separatorChar != '\\' || attempt >= OPEN_BACKOFF_MILLIS.size) throw denied
                // low-level-sync: blocking-thread - the open runs in a non-suspending block under the store locks; the
                // wait is bounded (about 255 ms in all) and only Windows takes this path
                try {
                    Thread.sleep(OPEN_BACKOFF_MILLIS[attempt++])
                } catch (interrupted: InterruptedException) {
                    // The same answer as an interrupted channel read, an IOException, so the call still returns a value; the
                    // status goes back on the thread and InterruptHygiene drops it again if it was found clear.
                    Thread.currentThread().interrupt()
                    InterruptHygiene.noteRestored()
                    throw ClosedByInterruptException().apply { initCause(interrupted) }
                }
            }
        }
    }

    private fun write(properties: Properties) {
        val buffer = ByteArrayOutputStream()
        val writer = OutputStreamWriter(buffer, StandardCharsets.UTF_8)
        properties.store(writer, null)
        writer.flush()
        // The temporary sibling is `<temporaryPrefixOf(file name)><digits>.tmp`, the shape clear() recognizes as this store's own.
        val result: FileResult<Unit> = readGate.write(lockKey) {
            files.writeAtomically(
                file.absolutePath,
                buffer.toByteArray(),
                WriteOptions(Durability.Synced, createParentDirectories = true, tempPrefix = tempPrefix, ownerOnly = true),
            )
        }
        if (result is FileResult.Failure) {
            val error: FileError = result.error
            throw IOException(error.toString(), (error as? FileError.Io)?.cause)
        }
    }

    private companion object {
        // Digits of Long.toUnsignedString, which the JDK's createTempFile put after the prefix in 4.x.
        const val MAX_LEGACY_TEMPORARY_DIGITS: Int = 20

        // Process-wide, one entry per file with a user: entries vanish when no cycle holds or awaits the key.
        val LOCKS: KeyedMutex<String> = KeyedMutex()
    }
}

/**
 * The key of the lock shared by every store over one file: the canonical path (or the absolute one),
 * Unicode-normalized and folded through the full case mapping, by `PathKey.of(path, CaseFolding.Always)` of
 * kmptoolkit-files (lowercase, uppercase, lowercase, then
 * NFC again, because case mapping can leave a decomposed sequence): `ß`, the capital sharp s `ẞ` and `ss`,
 * the Greek sigma forms, the long s `ſ` and `s`, the Kelvin sign and `k` each get one key. Two paths whose
 * uppercase forms after lowercasing are equal always get the same key. The formula was checked against the
 * full case-folding table of the Unicode version of the JDK it was written on: no group of code points that
 * fold to one string is split by it (over-folding, joining names a volume keeps apart, only costs parallelism). Folded always, never probed: a case-sensitive volume
 * only loses some parallelism between `Settings` and `settings` (two files behind one lock; the
 * guarded block never suspends, and a write nests only the cross-process file lock, always second, so nothing can deadlock), while a
 * volume that folds case would otherwise lose keys, because the canonical path of a file that does
 * not exist yet keeps the spelling it was given. Probing the volume would need file I/O in a
 * constructor. A volume with a folding table of its own could still treat two names whose capitals
 * differ as one file; no such case is known for APFS or NTFS.
 */
internal fun jvmStorageLockKey(file: File): String {
    val path: String = try {
        file.canonicalPath
    } catch (_: IOException) {
        file.absoluteFile.normalize().path
    } catch (_: SecurityException) {
        file.absoluteFile.normalize().path
    }
    return PathKey.of(path, CaseFolding.Always)
}

// MAX_TEMP_PREFIX_BYTES minus "~" and 16 hex characters of the hash.
private const val HASHED_PREFIX_KEPT_BYTES: Int = FileAccessConfig.MAX_TEMP_PREFIX_BYTES - 17

/**
 * The prefix of this store's temporary siblings. The file name itself (the 4.x shape) when it fits
 * [FileAccessConfig.MAX_TEMP_PREFIX_BYTES]; otherwise the name cut at a code point boundary to 215 UTF-8 bytes, `~`,
 * and the first 8 bytes of SHA-256 of the whole name as 16 lowercase hex characters: at most 232 bytes, stable, and
 * different for two names that share their first 215 bytes (`~` after digits-only legacy matching also keeps a short
 * store's rule from matching it). A name this host cannot use for a file (Windows: `:`, `*`, a device name) takes
 * the same hashed shape with the characters replaced, so that asking for the prefix never throws; what the host
 * makes of the store file itself is then a typed failure of the operation.
 */
internal fun temporaryPrefixOf(fileName: String): String {
    val usable: Boolean = FileNames.isPlainName(fileName + "0.tmp")
    if (usable && fileName.toByteArray(StandardCharsets.UTF_8).size <= FileAccessConfig.MAX_TEMP_PREFIX_BYTES) {
        return fileName
    }
    var bytes = 0
    var end = 0
    while (end < fileName.length) {
        val codePoint: Int = fileName.codePointAt(end)
        val width: Int = when {
            codePoint < 0x80 -> 1
            codePoint < 0x800 -> 2
            codePoint < 0x10000 -> 3
            else -> 4
        }
        if (bytes + width > HASHED_PREFIX_KEPT_BYTES) break
        bytes += width
        end += Character.charCount(codePoint)
    }
    val digest: ByteArray = Jca.sha256(fileName.toByteArray(StandardCharsets.UTF_8))
    val hash: String = digest.take(8).joinToString("") { "%02x".format(it) }
    val kept: String = fileName.substring(0, end)
    val prefix: String = kept + "~" + hash
    if (FileNames.isPlainName(prefix + "0.tmp")) return prefix
    // A device name is refused whatever follows it, hence the leading "~".
    return "~" + kept.take(SAFE_PREFIX_CHARS).map { if (it.isLetterOrDigit() || it == '-') it else '_' }.joinToString("") + "~" + hash
}

private const val SAFE_PREFIX_CHARS: Int = 32

/** The pauses before an open that Windows refused is tried again. */
private val OPEN_BACKOFF_MILLIS: LongArray = longArrayOf(1, 2, 4, 8, 16, 32, 64, 128)
