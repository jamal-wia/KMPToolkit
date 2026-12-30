package io.github.jamal_wia.kmptoolkit.core.audio.ffm

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.concurrent.atomic.AtomicLong

/**
 * Preallocated ring of samples between a system IO procedure and a stream thread: one writer, one reader. Neither side
 * blocks or allocates. Positions count samples since the ring was made and only grow.
 */
internal class SampleRing(private val capacity: Int) {
    private val data: FloatArray = FloatArray(capacity)

    // low-level-sync: native-callback - one side is the real-time IO thread, which must neither block nor allocate
    private val head: AtomicLong = AtomicLong()

    // low-level-sync: native-callback - as for head
    private val tail: AtomicLong = AtomicLong()

    // low-level-sync: native-callback - discard() comes from a third thread; only the reader moves the tail
    private val discardTo: AtomicLong = AtomicLong()

    /** How many samples were ever written. */
    val written: Long get() = head.get()

    /** How many samples have left the ring, read or discarded. */
    val consumed: Long get() = maxOf(tail.get(), discardTo.get())

    val available: Int get() = (head.get() - consumed).toInt()

    val space: Int get() = capacity - (head.get() - tail.get()).toInt()

    /** Appends [count] samples of native or heap memory, or nothing when they do not fit. */
    fun write(source: MemorySegment, count: Int): Boolean = append(count) { from, at, length ->
        MemorySegment.copy(source, ValueLayout.JAVA_FLOAT_UNALIGNED, from.toLong() * Float.SIZE_BYTES, data, at, length)
    }

    /** Appends the first [count] samples of [source], or nothing when they do not fit. */
    fun write(source: FloatArray, count: Int): Boolean = append(count) { from, at, length ->
        System.arraycopy(source, from, data, at, length)
    }

    /** Takes up to [count] samples; returns how many. */
    fun read(target: FloatArray, count: Int): Int = take(count) { at, to, length ->
        System.arraycopy(data, at, target, to, length)
    }

    /** Takes up to [count] samples into [target]; returns how many. */
    fun read(target: MemorySegment, count: Int): Int = take(count) { at, to, length ->
        MemorySegment.copy(data, at, target, ValueLayout.JAVA_FLOAT_UNALIGNED, to.toLong() * Float.SIZE_BYTES, length)
    }

    /** Drops everything written so far. */
    fun discard() {
        discardTo.set(head.get())
    }

    private inline fun append(count: Int, copy: (from: Int, at: Int, length: Int) -> Unit): Boolean {
        val start: Long = head.get()
        if (count > capacity - (start - tail.get())) return false
        val at: Int = (start % capacity).toInt()
        val first: Int = minOf(count, capacity - at)
        copy(0, at, first)
        if (count > first) copy(first, 0, count - first)
        head.set(start + count)
        return true
    }

    private inline fun take(count: Int, copy: (at: Int, to: Int, length: Int) -> Unit): Int {
        val start: Long = maxOf(tail.get(), discardTo.get())
        val length: Int = minOf(count.toLong(), head.get() - start).toInt().coerceAtLeast(0)
        val at: Int = (start % capacity).toInt()
        val first: Int = minOf(length, capacity - at)
        if (first > 0) copy(at, 0, first)
        if (length > first) copy(0, first, length - first)
        tail.set(start + length)
        return length
    }
}
