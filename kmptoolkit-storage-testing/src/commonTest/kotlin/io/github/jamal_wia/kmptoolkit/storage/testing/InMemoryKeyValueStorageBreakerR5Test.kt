package io.github.jamal_wia.kmptoolkit.storage.testing

import io.github.jamal_wia.kmptoolkit.storage.StorageResult
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlinx.coroutines.test.runTest

/**
 * Breaker round 5 of group sto-api (STO-2/STO-3, plan 3.8, D-10, T15, ticket release-5-1-0).
 *
 * It attacks the round 4 fix (each read of `writes` and `contents` is a mutable copy that is the caller's own,
 * KDoc of both getters and 06-testing.md) on every target, through the views a caller reaches from the copy
 * (sub-lists, iterators, key/value/entry views, `setValue` on an entry), and over time: a copy taken before a
 * later `put` must not follow it, and two reads must never be the same object.
 */
@OptIn(ExperimentalAtomicApi::class)
class InMemoryKeyValueStorageBreakerR5Test {

    @Test
    fun `a copy and every view reached from it stay the callers own at every size and over later writes`() = runTest {
        for (size: Int in 0..3) {
            val backing = InMemoryKeyValueStorage.Backing()
            val fixture = InMemoryKeyValueStorage(backing = backing)
            val other = InMemoryKeyValueStorage(backing = backing)
            val keys: List<String> = (1..size).map { "k$it" }
            keys.forEach { assertEquals(StorageResult.Success(Unit), fixture.put(it, "v-$it")) }
            val expected: Map<String, String> = keys.associateWith { "v-$it" }

            val first: List<String> = fixture.writes
            val second: List<String> = fixture.writes
            assertNotSame(first, second, "size=$size: two reads of writes answered one object")
            assertNotSame(fixture.contents, fixture.contents, "size=$size: two reads of contents answered one object")

            // Views of a writes copy: a sub-list, an iterator's remove, add at the front.
            @Suppress("UNCHECKED_CAST")
            val log: MutableList<String> = first as MutableList<String>
            log.subList(0, log.size).clear()
            log.add(0, "ghost")
            val logIterator: MutableIterator<String> = log.iterator()
            logIterator.next()
            logIterator.remove()
            log.add("ghost-2")

            // Views of a contents copy: an entry's setValue, the key view, the value view, an entry iterator.
            @Suppress("UNCHECKED_CAST")
            val entries: MutableMap<String, String> = fixture.contents as MutableMap<String, String>
            entries.entries.forEach { entry: MutableMap.MutableEntry<String, String> -> entry.setValue("overwritten") }
            entries.keys.removeAll { it == "k1" }
            entries.values.remove("overwritten")
            val entryIterator: MutableIterator<MutableMap.MutableEntry<String, String>> = entries.entries.iterator()
            while (entryIterator.hasNext()) {
                entryIterator.next()
                entryIterator.remove()
            }
            entries["ghost"] = "v"

            assertEquals(keys, fixture.writes, "size=$size: the record was changed through a view of a copy")
            assertEquals(keys, second, "size=$size: changing one copy changed another")
            assertEquals(expected, fixture.contents, "size=$size: the store was changed through a view of a copy")
            assertEquals(expected, other.contents, "size=$size: another instance over the backing saw a copy's change")
            for ((key: String, value: String) in expected) {
                assertEquals(StorageResult.Success<String?>(value), other.get(key), "size=$size: $key read back changed")
            }
            assertEquals(StorageResult.Success<String?>(null), other.get("ghost"), "size=$size: a copy's entry reached the store")

            // Over time: a copy taken now must not follow a later write, remove or clear.
            val before: List<String> = fixture.writes
            val contentsBefore: Map<String, String> = fixture.contents
            assertEquals(StorageResult.Success(Unit), fixture.put("later", "x"))
            assertEquals(StorageResult.Success(Unit), other.remove("k1"))
            assertEquals(keys, before, "size=$size: an earlier writes copy followed a later put")
            assertEquals(expected, contentsBefore, "size=$size: an earlier contents copy followed a later put or remove")
            assertEquals(StorageResult.Success(Unit), other.clear())
            assertEquals(expected, contentsBefore, "size=$size: an earlier contents copy followed a clear")
            assertEquals(keys + "later", fixture.writes, "size=$size: the record is not the calls made")
            assertEquals(emptyMap(), fixture.contents, "size=$size: clear through another instance did not empty the backing")
        }
    }
}
