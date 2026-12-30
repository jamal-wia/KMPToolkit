package io.github.jamal_wia.kmptoolkit.core.audio.ffm

import java.util.concurrent.atomic.AtomicLong

/**
 * Where in a [SampleRing] frames are missing: the writer notes the ring position a gap sits before, the reader takes
 * the gaps as its reading passes them. Preallocated; one writer, one reader, neither blocks.
 */
internal class GapLog(private val capacity: Int = 64) {
    private val positions: LongArray = LongArray(capacity)
    private val lengths: LongArray = LongArray(capacity)

    // low-level-sync: native-callback - written by the real-time IO thread, which must neither block nor allocate
    private val head: AtomicLong = AtomicLong()

    // low-level-sync: native-callback - as for head
    private val tail: AtomicLong = AtomicLong()

    /** Notes [frames] missing before [position]; `false` when the log is full. */
    fun add(position: Long, frames: Long): Boolean {
        val at: Long = head.get()
        if (at - tail.get() >= capacity) return false
        positions[(at % capacity).toInt()] = position
        lengths[(at % capacity).toInt()] = frames
        head.set(at + 1)
        return true
    }

    /** Hands [each] gap that sits before [end], oldest first, and forgets it. */
    inline fun take(end: Long, each: (position: Long, frames: Long) -> Unit) {
        while (true) {
            val position: Long = peek()
            if (position >= end) return
            val frames: Long = length()
            drop()
            each(position, frames)
        }
    }

    fun peek(): Long = if (tail.get() == head.get()) Long.MAX_VALUE else positions[(tail.get() % capacity).toInt()]

    fun length(): Long = lengths[(tail.get() % capacity).toInt()]

    fun drop() {
        tail.incrementAndGet()
    }

    fun clear() {
        tail.set(head.get())
    }
}
