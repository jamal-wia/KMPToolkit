package io.github.jamal_wia.kmptoolkit.files

/**
 * One regular file held open for writing in place, created by [FileAccess.openWriter]. It owns one descriptor until
 * [close]; nothing closes it for you, so close it when done, also on failure.
 *
 * Not thread-safe: a writer has one owner. Every call does blocking I/O. After [close] every call that would touch the
 * file returns [FileError.Io] with a [ClosedException] cause; [close] itself can be repeated.
 *
 * [size] is the writer's own view: the size of the file when it was opened, extended by the writer's successful writes.
 * Changes made by anybody else are not seen. A failed write leaves [size] unchanged, although part of its bytes may
 * have reached the file past it; the next [append] writes over them.
 *
 * The writer holds the file, not the name. Outside Windows, when the path is replaced, renamed or deleted while the
 * writer is open, later writes still go to the file that was opened. On Windows, when the runtime
 * offers `NOSHARE_DELETE`, a `writeAtomically` of the path fails with [FileError.AccessDenied] and a `move` or `delete`
 * of it with [FileError.Io] while the writer is open. On the JVM and Android an interrupt of the calling thread
 * during a call may close the file; later calls then fail.
 *
 * On iOS a descriptor opened while the device was unlocked keeps working after the lock for a file of protection class
 * [FileProtection.CompleteUntilFirstUserAuthentication] or [FileProtection.CompleteUnlessOpen]; [FileProtection.Complete]
 * takes away access shortly after the lock, open or not.
 *
 * @since 8.0.0
 */
public interface FileWriter {
    /** The path the writer was opened with, without trailing separators. */
    public val path: String

    /** The size of the file in bytes as this writer sees it; keeps its last value after [close]. */
    public val size: Long

    /**
     * Writes `bytes[offset until offset + length]` at [size] and returns the new size. All of them or a failure.
     *
     * @throws IllegalArgumentException when [offset] and [length] are not a range of [bytes].
     */
    public fun append(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): FileResult<Long>

    /**
     * Writes `bytes[offset until offset + length]` at [position], overwriting what is there. Writing past [size] extends
     * the file; the gap reads as zeros. An empty range changes nothing.
     *
     * @throws IllegalArgumentException when [position] is negative, `position + length` overflows, or [offset] and
     *   [length] are not a range of [bytes].
     */
    public fun writeAt(position: Long, bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): FileResult<Unit>

    /**
     * Makes what has been written durable. [Durability.Buffered] does nothing; [Durability.Synced] syncs the file;
     * [Durability.SyncedWithDirectory] also flushes the device cache where the platform can (iOS: `F_FULLFSYNC`) and
     * syncs the directory holding [path] (nothing to sync on Windows).
     */
    public fun sync(durability: Durability = Durability.Synced): FileResult<Unit>

    /**
     * Releases the descriptor. It does not sync: call [sync] first when the content must survive power loss. The writer
     * is closed even when this returns a failure; a second call is [FileResult.Success].
     */
    public fun close(): FileResult<Unit>
}

/**
 * The cause inside [FileError.Io] when a [FileWriter] is used after [FileWriter.close].
 *
 * @since 8.0.0
 */
public class ClosedException : Exception("The file writer is closed")

/**
 * The cause inside [FileError.Io] when [FileAccess.openWriter] found a file of another size than the one expected.
 *
 * @property expected the `expectedSize` given to [FileAccess.openWriter].
 * @property actual the size of the opened file.
 * @since 8.0.0
 */
public class UnexpectedSizeException(
    public val expected: Long,
    public val actual: Long,
) : Exception("Expected a file of $expected bytes, found $actual")
