package io.github.jamal_wia.kmptoolkit.files.testing

import java.lang.ref.WeakReference
import io.github.jamal_wia.kmptoolkit.files.isSuccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Unit Q round 3 breaker (resource-starvation + lifecycle-chaos) of the fake's hook cell and node table. Contracts: KDoc of
 * `FakeFileAccess.beforeOperation` (a property setter replaces the hook; null clears it), and the fake models a file system, so
 * a removed file must not keep a node forever (orphans are "Pruned once no durable entry can reach it").
 */
class FakeFileAccessLeakQBreakerR3Test {

    private class Hook(val onRun: () -> Unit) : (FakeOperation, String) -> Unit {
        val ballast: ByteArray = ByteArray(8192)
        override fun invoke(operation: FakeOperation, path: String) = onRun()
    }

    private fun gcUntil(condition: () -> Boolean): Boolean {
        val pressure: MutableList<ByteArray> = ArrayList()
        repeat(600) {
            System.gc()
            if (condition()) return true
            runCatching { pressure += ByteArray(4 * 1024 * 1024) }
            if (pressure.size > 8) pressure.clear()
            Thread.yield()
        }
        return condition()
    }

    private fun installMany(fake: FakeFileAccess, count: Int, runs: IntArray, refs: MutableList<WeakReference<Hook>>) {
        repeat(count) { i: Int ->
            val hook = Hook { runs[0]++ }
            refs += WeakReference(hook)
            fake.beforeOperation = hook
            if (i % 5 == 0) fake.metadata("/probe")
            if (i % 11 == 10) fake.beforeOperation = null
        }
    }

    @Test
    fun aThousandReplacedAndClearedHooksAreCollectedAndOnlyTheInstalledOneIsHeld() {
        val fake = FakeFileAccess()
        val runs = IntArray(1)
        val refs: MutableList<WeakReference<Hook>> = ArrayList()
        installMany(fake, 1000, runs, refs)
        installMany(fake, 1, runs, refs)
        val before: Int = runs[0]
        fake.metadata("/probe")
        assertEquals(before + 1, runs[0], "control: the installed hook runs once per operation")
        assertTrue(gcUntil { refs.dropLast(1).all { it.get() == null } }, "replaced hooks retained: ${refs.dropLast(1).count { it.get() != null }} of ${refs.size - 1}")
        assertNotNull(refs.last().get(), "control: the installed hook is reachable through the fake")
        fake.beforeOperation = null
        assertTrue(gcUntil { refs.last().get() == null }, "a cleared hook is still reachable through the fake")
        val after: Int = runs[0]
        fake.metadata("/probe")
        assertEquals(after, runs[0], "a cleared hook ran")
    }

    private fun nodeCount(fake: FakeFileAccess): Int {
        val opsField = FakeFileAccess::class.java.getDeclaredField("ops").apply { isAccessible = true }
        val ops: Any = opsField.get(fake)!!
        val nodes = ops.javaClass.getDeclaredField("nodes").apply { isAccessible = true }
        return (nodes.get(ops) as Map<*, *>).size
    }

    @Test
    fun createdAndRemovedFilesLeaveNoNodesBehindAcrossThousandsOfCycles() {
        val fake = FakeFileAccess()
        fake.createDirectory("/work")
        val empty: Int = nodeCount(fake)
        repeat(100) { fake.createFile("/work/keep-$it", ByteArray(8)) }
        assertEquals(empty + 100, nodeCount(fake), "control: files are nodes")
        repeat(100) { assertTrue(fake.delete("/work/keep-$it").isSuccess, "delete keep-$it") }
        repeat(3000) { i: Int ->
            fake.writeAtomically("/work/f", ByteArray(16) { i.toByte() })
            if (i % 3 == 0) fake.markAllDurable()
            if (i % 2 == 0) assertTrue(fake.delete("/work/f").isSuccess)
        }
        fake.delete("/work/f")
        fake.markAllDurable()
        repeat(300) { // enough unlinks to cross the prune threshold once more after the last durable sync
            fake.createFile("/work/t", ByteArray(1))
            fake.delete("/work/t")
        }
        // At most the prune threshold of orphans may wait for a prune; the table must not grow with the cycle count.
        val remaining: Int = nodeCount(fake)
        assertTrue(remaining <= empty + 260, "node table grew with the cycles: $remaining nodes (empty fake: $empty)")
    }
}
