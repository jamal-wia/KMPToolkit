package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/**
 * A bounded buffer of one consumer. A consumer that is slow loses the oldest items, never delays the producer, and
 * is told how much it lost on the next item of the same key. When an item of another group (recording) arrives and
 * nothing of a key is buffered any more, its loss is forgotten: what was lost from the end of a recording is not
 * reported in the next one. After [close] nothing more is accepted and [items] completes once what is buffered has
 * been taken.
 *
 * @param keyOf items whose losses are reported together.
 * @param groupOf the recording an item belongs to.
 * @param weightOf how much losing an item counts.
 * @param report the item to hand out, with whatever says that [lost] was dropped before it.
 */
internal class LossyBuffer<T : Any>(
    private val keyOf: (T) -> Any,
    private val groupOf: (T) -> Any,
    private val weightOf: (T) -> Long,
    private val report: (item: T, lost: Long) -> List<T>,
) {
    private data class State<T>(val items: List<T>, val lost: Map<Any, Loss>, val closed: Boolean)

    private data class Loss(val group: Any, val amount: Long)

    private val state: MutableStateFlow<State<T>> = MutableStateFlow(State(emptyList(), emptyMap(), closed = false))

    fun offer(item: T, capacity: Int) {
        state.update { buffer ->
            if (buffer.closed) return@update buffer
            val items: MutableList<T> = buffer.items.toMutableList()
            val lost: MutableMap<Any, Loss> = buffer.lost.toMutableMap()
            items.add(item)
            while (items.size > capacity) {
                val dropped: T = items.removeAt(0)
                val key: Any = keyOf(dropped)
                lost[key] = Loss(groupOf(dropped), (lost[key]?.amount ?: 0L) + weightOf(dropped))
            }
            if (lost.isNotEmpty()) {
                val buffered: Set<Any> = items.mapTo(mutableSetOf(), keyOf)
                val group: Any = groupOf(item)
                lost.entries.retainAll { it.key in buffered || it.value.group == group }
            }
            State(items, lost, closed = false)
        }
    }

    /** Forgets everything buffered and not yet taken. */
    fun clear() {
        state.update { State(emptyList(), emptyMap(), it.closed) }
    }

    fun close() {
        state.update { it.copy(closed = true) }
    }

    /** Hands the buffered and later items to [collector] until [close] was called and the buffer is empty. */
    suspend fun drain(collector: FlowCollector<T>) {
        while (true) {
            state.first { it.items.isNotEmpty() || it.closed }
            val before: State<T> = state.getAndUpdate { buffer ->
                val head: T = buffer.items.firstOrNull() ?: return@getAndUpdate buffer
                State(buffer.items.drop(1), buffer.lost - keyOf(head), buffer.closed)
            }
            val head: T? = before.items.firstOrNull()
            if (head != null) {
                for (item in report(head, before.lost[keyOf(head)]?.amount ?: 0L)) collector.emit(item)
            } else if (before.closed) {
                return
            }
        }
    }

    private val collected: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /**
     * The one buffer as a flow: collecting it does not subscribe anew, so what arrived before the first collection
     * is there. It takes one collector at a time: two would each get only part of the items, with nothing reported
     * lost, so the second fails with [IllegalStateException].
     */
    val items: Flow<T> = flow {
        check(collected.compareAndSet(expect = false, update = true)) {
            "PreparedRecording.audio has one collector at a time; collect AudioRecorder.audio for several"
        }
        try {
            drain(this)
        } finally {
            collected.value = false
        }
    }
}

/**
 * A hot stream whose every collector has its own [LossyBuffer], created when it starts collecting. It never
 * completes.
 */
internal class LossyFanOut<T : Any>(
    private val keyOf: (T) -> Any,
    private val groupOf: (T) -> Any,
    private val weightOf: (T) -> Long,
    private val report: (item: T, lost: Long) -> List<T>,
) {
    private val slots: MutableStateFlow<List<LossyBuffer<T>>> = MutableStateFlow(emptyList())

    /** A buffer of its own, fed by the caller only. */
    fun newBuffer(): LossyBuffer<T> = LossyBuffer(keyOf, groupOf, weightOf, report)

    fun offer(item: T, capacity: Int) {
        for (slot in slots.value) slot.offer(item, capacity)
    }

    /** Forgets everything buffered and not yet taken. */
    fun clear() {
        for (slot in slots.value) slot.clear()
    }

    /** Collecting subscribes; it never completes. */
    val items: Flow<T> = flow {
        val slot: LossyBuffer<T> = newBuffer()
        slots.update { it + slot }
        try {
            slot.drain(this)
        } finally {
            slots.update { it - slot }
        }
    }
}
