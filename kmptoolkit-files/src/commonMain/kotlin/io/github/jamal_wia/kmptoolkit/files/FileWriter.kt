package io.github.jamal_wia.kmptoolkit.files

/**
 * One file open for in-place writing. Not thread-safe; one owner. Every member after [close] returns a failure;
 * [close] itself is idempotent.
 *
 * @since 8.0.0
 */
public interface FileWriter {
    public val path: String

    /** Size as this writer sees it: the end of its own writes. */
    public val size: Long

    /** Writes at the end, that is at [size], and returns the new size. */
    public fun append(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): FileResult<Long>

    /** Writes at [position]. */
    public fun writeAt(
        position: Long,
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): FileResult<Unit>

    public fun sync(durability: Durability = Durability.Synced): FileResult<Unit>

    public fun close(): FileResult<Unit>
}
