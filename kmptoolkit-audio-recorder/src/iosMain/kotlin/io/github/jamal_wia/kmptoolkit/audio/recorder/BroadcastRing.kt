@file:OptIn(ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import platform.posix.unlink
import platform.posix.stat
import kotlinx.cinterop.ptr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.alloc
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionCompleteUntilFirstUserAuthentication
import platform.Foundation.NSFileProtectionKey
import platform.posix.O_CREAT
import platform.posix.O_RDONLY
import platform.posix.O_RDWR
import platform.posix.O_TRUNC
import platform.posix.close
import platform.posix.open
import platform.posix.pread
import platform.posix.pwrite
import platform.posix.rename

/*
 * The ring file two processes share: one writer (the broadcast extension), one reader (the app). It goes through
 * pwrite and pread rather than a mapping, so the kernel orders the samples before the cursor that announces them.
 * Layout, little endian: magic, version, sample rate, channel count (4 bytes each); capacity in frames, session id,
 * frames written (8 bytes each); finished flag (4 bytes); at 44 the flag that the writer failed to write a file of its own (4 bytes);
 * at 48 the frame the write in progress reaches (8 bytes);
 * at 56 the writer's last heartbeat, host nanoseconds since boot (8 bytes); then capacity * channels Float32 samples.
 */

private const val MAGIC: Int = 0x42524B4D
private const val VERSION: Int = 2
private const val HEADER_BYTES: Int = 64
private const val WRITTEN_OFFSET: Int = 32
private const val FINISHED_OFFSET: Int = 40
private const val FILE_FAILED_OFFSET: Int = 44
private const val WRITING_OFFSET: Int = 48
private const val HEARTBEAT_OFFSET: Int = 56
private const val FILE_MODE: Int = 420

/** The ring of one track of a channel inside [directory]. */
internal fun ringPath(directory: String, channelName: String, track: BroadcastTrack): String =
    "$directory/$channelName-${if (track == BroadcastTrack.MICROPHONE) "mic" else "app"}.ring"

internal class RingHeader(
    val sampleRate: Int,
    val channelCount: Int,
    val capacityFrames: Long,
    val sessionId: Long,
    val writtenFrames: Long,
    val finished: Boolean,
    /** Frames the write in progress reaches; the samples it replaces are no longer readable. */
    val writingFrames: Long,
    /** When the writing process last said it is alive. */
    val heartbeatNanos: Long,
    /** The writing process could not write a file of its own. */
    val fileFailed: Boolean,
)

internal class BroadcastRingWriter private constructor(
    private var descriptor: Int,
    val sampleRate: Int,
    val channelCount: Int,
    private val capacityFrames: Long,
) {
    private var written: Long = 0

    /** Published before the samples, so that a reader copying at the same time drops what is being replaced. */
    fun announce(upToFrames: Long) {
        if (descriptor >= 0) putBytes(descriptor, WRITING_OFFSET, littleEndian(upToFrames, Long.SIZE_BYTES))
    }

    private var fileFailed: Boolean = false

    /** Tells the reader that a file of the writing process could not be written. Stays for the life of the ring. */
    fun markFileFailed() {
        if (descriptor < 0 || fileFailed) return
        fileFailed = true
        putBytes(descriptor, FILE_FAILED_OFFSET, littleEndian(1, Int.SIZE_BYTES))
    }

    fun beat(nowNanos: Long) {
        if (descriptor >= 0) putBytes(descriptor, HEARTBEAT_OFFSET, littleEndian(nowNanos, Long.SIZE_BYTES))
    }

    fun write(samples: FloatArray, frames: Int) {
        if (descriptor < 0 || frames <= 0) return
        announce(written + frames)
        // More than the ring holds: only the newest part can survive.
        var done: Int = (frames - capacityFrames).coerceAtLeast(0).toInt()
        written += done
        while (done < frames) {
            val at: Long = written % capacityFrames
            val count: Int = minOf((frames - done).toLong(), capacityFrames - at).toInt()
            samples.usePinned { pinned ->
                pwrite(
                    descriptor,
                    pinned.addressOf(done * channelCount),
                    (count * channelCount * Float.SIZE_BYTES).convert(),
                    HEADER_BYTES + at * channelCount * Float.SIZE_BYTES,
                )
            }
            done += count
            written += count
        }
        putBytes(descriptor, WRITTEN_OFFSET, littleEndian(written, Long.SIZE_BYTES))
    }

    fun finish() {
        if (descriptor < 0) return
        putBytes(descriptor, FINISHED_OFFSET, littleEndian(1, Int.SIZE_BYTES))
        close(descriptor)
        descriptor = -1
    }

    companion object {
        /** Replaces the ring at [path] in one step; `null` when the container cannot be written. */
        fun create(
            path: String,
            sampleRate: Int,
            channelCount: Int,
            capacityFrames: Long,
            sessionId: Long,
            heartbeatNanos: Long = 0,
        ): BroadcastRingWriter? {
            val temporary = "$path.new"
            val descriptor: Int = open(temporary, O_RDWR or O_CREAT or O_TRUNC, FILE_MODE)
            if (descriptor < 0) return null
            val header: ByteArray = ByteArray(HEADER_BYTES)
            listOf(MAGIC, VERSION, sampleRate, channelCount).forEachIndexed { index, value ->
                littleEndian(value.toLong(), Int.SIZE_BYTES).copyInto(header, index * Int.SIZE_BYTES)
            }
            littleEndian(capacityFrames, Long.SIZE_BYTES).copyInto(header, 16)
            littleEndian(sessionId, Long.SIZE_BYTES).copyInto(header, 24)
            littleEndian(heartbeatNanos, Long.SIZE_BYTES).copyInto(header, HEARTBEAT_OFFSET)
            putBytes(descriptor, 0, header)
            // Readable after the screen locks, by an app that opens it then.
            NSFileManager.defaultManager.setAttributes(
                mapOf<Any?, Any?>(NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication),
                ofItemAtPath = temporary,
                error = null,
            )
            if (rename(temporary, path) != 0) {
                close(descriptor)
                return null
            }
            return BroadcastRingWriter(descriptor, sampleRate, channelCount, capacityFrames)
        }
    }
}

/** What [readRing] found after the reader's position. */
internal class RingRead(
    val header: RingHeader,
    /** Interleaved frames from the position, empty when nothing new is there. */
    val samples: FloatArray,
    /** Frames between the position and the first of [samples] that the writer already overwrote. */
    val lostFrames: Long,
    val nextPosition: Long,
)

internal fun readRingHeader(path: String): RingHeader? {
    val file = RingFile(path)
    return try {
        file.header()
    } finally {
        file.close()
    }
}

/**
 * One ring as a reader follows it: the file stays open and is opened again only when the writer replaced it. Used from
 * one thread at a time.
 */
internal class RingFile(private val path: String) {
    private var descriptor: Int = -1
    private var inode: ULong = 0u

    fun header(): RingHeader? = opened()?.let { header(it) }

    /** Reads what follows [position]; `null` when there is no ring. */
    fun read(position: Long): RingRead? = opened()?.let { readRing(it, position) }

    /**
     * Removes the file that was read, never one the writer put in its place. The name is taken aside first: a check
     * of the name followed by an unlink of it could remove a ring created in between.
     */
    fun delete() {
        if (descriptor >= 0) {
            val aside = "$path.dead.$inode"
            if (rename(path, aside) == 0) {
                // A newer ring was caught: it goes back, unless an even newer one already has the name.
                if (inodeAt(aside) != inode && inodeAt(path) == null) rename(aside, path) else unlink(aside)
            }
        }
        close()
    }

    fun close() {
        if (descriptor >= 0) close(descriptor)
        descriptor = -1
    }

    private fun opened(): Int? {
        val now: ULong = inodeAt(path) ?: return null.also { close() }
        if (descriptor < 0 || now != inode) {
            close()
            descriptor = open(path, O_RDONLY)
            inode = now
        }
        return descriptor.takeIf { it >= 0 }
    }

    private fun inodeAt(path: String): ULong? = memScoped {
        val status = alloc<stat>()
        if (stat(path, status.ptr) == 0) status.st_ino else null
    }
}

/** Reads what follows [position]; `null` when there is no ring at [path]. */
internal fun readRing(path: String, position: Long): RingRead? {
    val file = RingFile(path)
    return try {
        file.read(position)
    } finally {
        file.close()
    }
}

private fun readRing(descriptor: Int, position: Long): RingRead? {
    val before: RingHeader = header(descriptor) ?: return null
    val oldest: Long = (before.writtenFrames - before.capacityFrames).coerceAtLeast(0)
    var from: Long = position.coerceIn(oldest, before.writtenFrames)
    val channels: Int = before.channelCount
    val samples = FloatArray((before.writtenFrames - from).toInt() * channels)
    var done: Long = 0
    while (from + done < before.writtenFrames) {
        val at: Long = (from + done) % before.capacityFrames
        val count: Long = minOf(before.writtenFrames - from - done, before.capacityFrames - at)
        samples.usePinned { pinned ->
            pread(
                descriptor,
                pinned.addressOf((done * channels).toInt()),
                (count * channels * Float.SIZE_BYTES).convert(),
                HEADER_BYTES + at * channels * Float.SIZE_BYTES,
            )
        }
        done += count
    }
    // The writer may have lapped the oldest samples while they were being copied.
    val after: RingHeader = header(descriptor) ?: return null
    val overwritten: Long = (maxOf(after.writingFrames, after.writtenFrames) - after.capacityFrames - from)
        .coerceIn(0, before.writtenFrames - from)
    from += overwritten
    return RingRead(
        header = before,
        samples = samples.copyOfRange((overwritten * channels).toInt(), samples.size),
        lostFrames = (from - position).coerceAtLeast(0),
        nextPosition = before.writtenFrames,
    )
}

private fun header(descriptor: Int): RingHeader? {
    val bytes = ByteArray(HEADER_BYTES)
    val read: Long = bytes.usePinned { pread(descriptor, it.addressOf(0), HEADER_BYTES.convert(), 0).convert() }
    if (read < HEADER_BYTES || number(bytes, 0, 4).toInt() != MAGIC || number(bytes, 4, 4).toInt() != VERSION) {
        return null
    }
    val channels: Int = number(bytes, 12, 4).toInt()
    val capacity: Long = number(bytes, 16, 8)
    if (channels !in 1..8 || capacity <= 0) return null
    return RingHeader(
        sampleRate = number(bytes, 8, 4).toInt(),
        channelCount = channels,
        capacityFrames = capacity,
        sessionId = number(bytes, 24, 8),
        writtenFrames = number(bytes, WRITTEN_OFFSET, 8),
        finished = number(bytes, FINISHED_OFFSET, 4) != 0L,
        writingFrames = number(bytes, WRITING_OFFSET, 8),
        heartbeatNanos = number(bytes, HEARTBEAT_OFFSET, 8),
        fileFailed = number(bytes, FILE_FAILED_OFFSET, 4) != 0L,
    )
}

private fun putBytes(descriptor: Int, offset: Int, bytes: ByteArray) {
    bytes.usePinned { pwrite(descriptor, it.addressOf(0), bytes.size.convert(), offset.convert()) }
}

private fun littleEndian(value: Long, size: Int): ByteArray = ByteArray(size) { (value shr (8 * it)).toByte() }

private fun number(bytes: ByteArray, offset: Int, size: Int): Long =
    (0 until size).fold(0L) { total, index -> total or ((bytes[offset + index].toLong() and 0xFF) shl (8 * index)) }
