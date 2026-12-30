package io.github.jamal_wia.kmptoolkit.storage.testing

import io.github.jamal_wia.kmptoolkit.storage.StorageError
import io.github.jamal_wia.kmptoolkit.storage.StorageResult
import io.github.jamal_wia.kmptoolkit.storage.errorOrNull
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Breaker round 1 of group sto-api (STO-2/STO-3, plan 3.8, D-10, T15, ticket release-5-1-0): the fixture
 * attacked with boundary input (huge values, empty key and value, near-collision keys), with the failure
 * knobs and with a restart over one backing.
 *
 * Contract (class KDoc and plan 3.8): safe from parallel threads, no write is lost, a failed operation has
 * no effect, a cancelled caller changes nothing, an entry may be visible in `contents` before its `writes`
 * record but never the other way round, knobs belong to the instance.
 */
@OptIn(ExperimentalAtomicApi::class)
class InMemoryKeyValueStorageBreakerR1Test {

    @Test
    fun `a restart after a sticky failure was cleared sees exactly the writes that succeeded and no knob`() = runTest {
        val backing = InMemoryKeyValueStorage.Backing()
        val before = InMemoryKeyValueStorage(backing = backing)
        before.put("kept", "1")
        before.failEveryOperationWith = StorageError.Unavailable()
        assertEquals(StorageError.Unavailable(), before.put("lost", "2").errorOrNull())
        assertEquals(StorageError.Unavailable(), before.clear().errorOrNull())
        before.failEveryOperationWith = null
        before.put("late", "3")
        before.failNextOperationWith = StorageError.Unavailable()

        val after = InMemoryKeyValueStorage(backing = backing)

        assertEquals(mapOf("kept" to "1", "late" to "3"), after.contents)
        assertEquals(emptyList(), after.writes)
        assertEquals(null, after.failNextOperationWith)
        assertEquals(null, after.failEveryOperationWith)
        assertEquals(StorageResult.Success("1"), after.get("kept"))
        // The old instance's armed knob is still its own.
        assertEquals(StorageError.Unavailable(), before.get("kept").errorOrNull())
    }

    @Test
    fun `huge values empty key and value and near-collision keys are kept apart and whole`() = runTest {
        val storage = InMemoryKeyValueStorage()
        val huge: String = "😀x".repeat(1_500_000)
        val nearlySame: List<String> = listOf("k", "K", "k ", " k", "k\u0000", "k​", "ｋ", "k\n", "k\r\n")

        assertEquals(StorageResult.Success(Unit), storage.put("huge", huge))
        assertEquals(StorageResult.Success(Unit), storage.put("", ""))
        nearlySame.forEachIndexed { index: Int, key: String -> assertEquals(StorageResult.Success(Unit), storage.put(key, "v$index")) }

        assertEquals(StorageResult.Success(huge), storage.get("huge"))
        assertEquals(StorageResult.Success(""), storage.get(""))
        nearlySame.forEachIndexed { index: Int, key: String -> assertEquals(StorageResult.Success("v$index"), storage.get(key), "key #$index") }
        assertEquals(nearlySame.size + 2, storage.contents.size)

        val unpairedAtTheEnd: String = "a".repeat(1_000_000) + "\uD800"
        val rejected: StorageError? = storage.put("tail", unpairedAtTheEnd).errorOrNull()
        assertTrue(rejected is StorageError.InvalidValue && rejected.key == "tail", "was $rejected")
        assertEquals(StorageResult.Success(null), storage.get("tail"))
        assertEquals(nearlySame.size + 2, storage.writes.size, "the rejected put left a record")
    }

    @Test
    fun `reads and removes under keys with unpaired surrogates answer normally and record nothing`() = runTest {
        val storage = InMemoryKeyValueStorage()
        storage.put("k", "v")

        for (key: String in listOf("\uD800", "a\uDC00", "\uDC00\uD800")) {
            assertEquals(StorageResult.Success(null), storage.get(key))
            assertEquals(StorageResult.Success(Unit), storage.remove(key))
        }

        assertEquals(mapOf("k" to "v"), storage.contents)
        assertEquals(listOf("k"), storage.writes)
    }
}
