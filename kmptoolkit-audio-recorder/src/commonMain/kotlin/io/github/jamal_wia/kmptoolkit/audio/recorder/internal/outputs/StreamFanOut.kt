package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/**
 * A hot stream whose every collector has its own bounded buffer. A slow collector loses the oldest items, never
 * delays the producer or the other collectors, and is told how much it lost on the next item of the same key. When
 * an item of another group (recording) arrives and nothing of a key is buffered any more, its loss is forgotten:
 * what was lost from the end of a recording is not reported in the next one.
 *
 * @param keyOf items whose losses are reported together.
 * @param groupOf the recording an item belongs to.
 * @param weightOf how much losing an item counts.
 * @param report the item to hand out, with whatever says that [lost] was dropped before it.
 */
internal class LossyFanOut<T : Any>(
    private val keyOf: (T) -> Any,
    private val groupOf: (T) -> Any,
    private val weightOf: (T) -> Long,
    private val report: (item: T, lost: Long) -> List<T>,
) {
    private data class Buffer<T>(val items: List<T>, val lost: Map<Any, Loss>)

    private data class Loss(val group: Any, val amount: Long)

    private val slots: MutableStateFlow<List<MutableStateFlow<Buffer<T>>>> = MutableStateFlow(emptyList())

    fun offer(item: T, capacity: Int) {
        for (slot in slots.value) {
            slot.update { buffer ->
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
                Buffer(items, lost)
            }
        }
    }

    /** Forgets everything buffered and not yet taken. */
    fun clear() {
        for (slot in slots.value) slot.value = Buffer(emptyList(), emptyMap())
    }

    /** Collecting subscribes; it never completes. */
    val items: Flow<T> = flow {
        val slot: MutableStateFlow<Buffer<T>> = MutableStateFlow(Buffer(emptyList(), emptyMap()))
        slots.update { it + slot }
        try {
            while (true) {
                slot.first { it.items.isNotEmpty() }
                val before: Buffer<T> = slot.getAndUpdate { buffer ->
                    val head: T = buffer.items.firstOrNull() ?: return@getAndUpdate buffer
                    Buffer(buffer.items.drop(1), buffer.lost - keyOf(head))
                }
                val head: T = before.items.firstOrNull() ?: continue
                for (item in report(head, before.lost[keyOf(head)]?.amount ?: 0L)) emit(item)
            }
        } finally {
            slots.update { it - slot }
        }
    }
}
