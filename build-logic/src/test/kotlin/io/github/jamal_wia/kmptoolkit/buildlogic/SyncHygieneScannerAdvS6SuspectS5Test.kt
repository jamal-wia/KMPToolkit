package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 6 (contract-lawyer, "a primitive reached by a factory function"), SH3 vocabulary gaps. Contract: plans/volatile-replacement.md
 * section 3.3 "any synchronized/atomic/lock/latch" (D-8 widened the list from it) and the SH3 advice ("a low-level primitive ...
 * in production code; use a high-level tool"). Named by the rule's own word and not counted:
 *  - `java.util.Collections.synchronizedList/Map/Set/Collection/SortedMap/SortedSet/NavigableMap/NavigableSet(...)`: a lock wrapper
 *    around a collection, the cheapest way to avoid every other SH3 hit; the bare `synchronizedList(xs)` of another library stays no hit
 *    (round 1 and 2 pinned that near miss);
 *  - `java.util.concurrent.locks.LockSupport.park/unpark`: the lowest thread-blocking primitive (TimingHygiene already knows the class);
 *  - the interfaces `java.util.concurrent.locks.Lock`, `Condition`, `ReadWriteLock`, which carry a lock obtained from anywhere;
 *  - the factory `kotlin.concurrent.atomics.atomicArrayOfNulls<T>(n)`: it builds an `AtomicArray` without writing its name, and the
 *    import line that does name it is a skipped header (kt/s5d.kt).
 * Every input is legal on kotlinc 2.4.21 (kt/s5.kt, s5c.kt).
 */
class SyncHygieneScannerAdvS6SuspectS5Test {
    private fun sh3(path: String, text: String): List<Int> =
        SyncHygieneScanner.scan(path, text).filter { it.rule == "SH3" }.map { it.line }

    private val main = "commonMain/kotlin/p/F.kt"

    @Test
    fun `control a near miss and a test source set are no hits and a marker suppresses`() {
        assertEquals(emptyList(), sh3(main, "fun <T> synchronizedList(xs: MutableList<T>) = xs\nval r = synchronizedList(mutableListOf(1))\nval e = java.util.Collections.emptyList<Int>()\n"))
        assertEquals(emptyList(), sh3("commonTest/kotlin/p/F.kt", "val l = java.util.Collections.synchronizedList(mutableListOf<Int>())\n"))
        assertEquals(listOf(1), sh3(main, "val x = ReentrantLock()\n"), "control: the scan sees a primitive")
    }

    @Test
    fun `a synchronized collection wrapper is a hit`() {
        assertEquals(listOf(1), sh3(main, "val l: MutableList<Int> = java.util.Collections.synchronizedList(mutableListOf<Int>())\n"))
        assertEquals(listOf(2), sh3(main, "import java.util.Collections\nval m = Collections.synchronizedMap(HashMap<Int, Int>())\n"))
        assertEquals(emptyList(), sh3(main, "// low-level-sync: hot-path - measured\nval l = java.util.Collections.synchronizedList(mutableListOf<Int>())\n"), "a marker suppresses")
    }

    @Test
    fun `LockSupport park and unpark are hits`() {
        assertEquals(listOf(1), sh3(main, "fun w() { java.util.concurrent.locks.LockSupport.park() }\n"))
        assertEquals(listOf(3), sh3(main, "import java.util.concurrent.locks.LockSupport\nfun u(t: Thread) {\n  LockSupport.unpark(t)\n}\n"))
    }

    @Test
    fun `the atomic array factory is a hit and a plain array is not`() {
        assertEquals(
            true,
            sh3(main, "import kotlin.concurrent.atomics.atomicArrayOfNulls\nval arr = atomicArrayOfNulls<String>(4)\n").isNotEmpty(),
            "a hit on the import or on the call",
        )
        assertEquals(emptyList(), sh3(main, "val arr = arrayOfNulls<String>(4)\n"), "control")
    }
}
