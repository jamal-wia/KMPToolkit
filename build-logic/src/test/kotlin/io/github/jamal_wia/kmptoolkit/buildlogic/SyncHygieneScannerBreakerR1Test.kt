package io.github.jamal_wia.kmptoolkit.buildlogic

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Breaker round 1 of group sync-0 (ticket 7.0.0): samples that try to slip low-level synchronisation
 * past [SyncHygieneScanner] (false negatives), make it fire on text that is not code (false positives),
 * or suppress a hit with a marker that is not a comment. Derived from plans/volatile-replacement.md
 * section 1.2 and 3.3 and its rulings (Q-1, Q-6, corrections 7 and 8), not from the regexes.
 */
class SyncHygieneScannerBreakerR1Test {

    private val main: String = "commonMain/kotlin/p/A.kt"
    private val ios: String = "iosMain/kotlin/p/A.kt"
    private val test: String = "jvmTest/kotlin/p/A.kt"

    private fun rules(path: String, vararg lines: String): List<String> =
        SyncHygieneScanner.scan(path, lines.joinToString("\n")).map { it.rule }

    // ---- SH1 false negatives ----

    @Test
    fun `SH1 flags the bracketed multi-annotation form`() {
        assertEquals(listOf("SH1"), rules(main, "@[Volatile] var x: Int = 0"))
        assertEquals(listOf("SH1"), rules(main, "@[JvmField Volatile] var x: Int = 0"))
    }

    @Test
    fun `a backtick test name containing a block-comment opener does not hide the code after it`() {
        // Backtick names are the norm for test functions; `src/*/kotlin` is a natural name in this repository.
        assertEquals(
            listOf("SH1"),
            rules(test, "fun `scans every src/*/kotlin folder`() {}", "@Volatile var x: Int = 0"),
        )
    }

    // ---- SH2 false negatives ----

    @Test
    fun `SH2 flags the self-assignment through this`() {
        assertEquals(
            listOf("SH1", "SH2"),
            rules(test, "@Volatile var n: Int = 0", "fun f() { this.n = this.n + 1 }"),
        )
    }

    @Test
    fun `SH2 flags the other compound assignments as it flags their self-assignment forms`() {
        // `n = n * 2` is flagged (ruling Q-1); `n *= 2` is the same read-modify-write.
        for (op in listOf("*=", "/=", "%=")) {
            assertEquals(listOf("SH1", "SH2"), rules(test, "@Volatile var n: Int = 1", "fun f() { n $op 2 }"), op)
        }
    }

    @Test
    fun `SH2 flags a stateCell declared with an explicit type argument`() {
        // StateCellTest itself declares `by stateCell<String?>(null)`.
        assertEquals(listOf("SH2"), rules(test, "var n by stateCell<Int>(0)", "fun f() { n++ }"))
    }

    @Test
    fun `SH2 flags a stateCell whose delegate is on the next line`() {
        assertEquals(
            listOf("SH2"),
            rules(test, "var budget: Map<String, Int>", "    by stateCell(emptyMap())", "fun f() { budget += \"a\" to 1 }"),
        )
    }

    // ---- SH3 false negatives ----

    @Test
    fun `SH3 flags the qualified and use-site forms of Synchronized`() {
        assertEquals(listOf("SH3"), rules(main, "@kotlin.jvm.Synchronized fun f() {}"))
        assertEquals(listOf("SH3"), rules(main, "@get:Synchronized val x: Int get() = 1"))
        assertEquals(listOf("SH3"), rules(main, "@set:Synchronized var x: Int = 1"))
    }

    @Test
    fun `SH3 flags the rest of the Atomic family`() {
        for (type in listOf(
            "AtomicIntegerArray", "AtomicLongArray", "AtomicReferenceArray",
            "AtomicIntegerFieldUpdater", "AtomicLongFieldUpdater", "AtomicReferenceFieldUpdater",
            "AtomicIntArray", "AtomicArray",
        )) {
            assertEquals(listOf("SH3"), rules(main, "private val a = $type(4)"), type)
        }
    }

    @Test
    fun `SH3 flags the other JVM locks and latches`() {
        for (code in listOf(
            "private val l = ReentrantReadWriteLock()",
            "private val l = StampedLock()",
            "private val s = java.util.concurrent.Semaphore(1)",
            "private val b = CyclicBarrier(2)",
        )) {
            assertEquals(listOf("SH3"), rules(main, code), code)
        }
    }

    @Test
    fun `SH3 flags the iOS locks in iosMain`() {
        // iosMain is a scanned production source set; without these, SH3 sees nothing on iOS.
        for (code in listOf("private val l = NSLock()", "private val l = NSRecursiveLock()")) {
            assertEquals(listOf("SH3"), rules(ios, code), code)
        }
    }

    // ---- suppression too lenient ----

    @Test
    fun `a low-level-sync marker inside a string literal suppresses nothing`() {
        assertEquals(
            listOf("SH1"),
            rules(main, "val doc: String = \"// low-level-sync: hot-path - not a comment\"", "@Volatile var x: Int = 0"),
        )
    }

    @Test
    fun `a low-level-sync marker inside a raw string suppresses nothing`() {
        assertEquals(
            listOf("SH3"),
            rules(main, "val sample: String = \"\"\"", "// low-level-sync: blocking-thread - sample text", "\"\"\"", "private val l = ReentrantLock()"),
        )
    }

    @Test
    fun `a sync-hygiene-ignore marker inside a string literal suppresses nothing`() {
        assertEquals(
            listOf("SH1", "SH2"),
            rules(test, "@Volatile var n: Int = 0", "fun f() { log(\"// sync-hygiene-ignore: SH2 guarded-by lock\"); n++ }"),
        )
    }

    // ---- false positives ----

    @Test
    fun `a string or KDoc that documents the marker format is not a malformed suppression`() {
        assertEquals(emptyList(), rules(main, "val hint: String = \"use '// low-level-sync: <category> - <reason>'\""))
        assertEquals(
            emptyList(),
            rules(main, "/**", " * Document it with `// low-level-sync: <category> - <reason>`.", " */", "val x: Int = 0"),
        )
    }

    @Test
    fun `quotes and comment openers inside character literals and templates stay out of the way`() {
        assertEquals(emptyList(), rules(main, "val c: Char = '/'; val d: Char = '*'; val q: String = \"\${'\"'}\"", "val x: Int = 0"))
        assertEquals(emptyList(), rules(main, "val s: String = \"\${\"/*\"}\"", "val x: Int = 0"))
        assertEquals(listOf("SH1"), rules(main, "val s: String = \"\${\"/*\"}\"", "@Volatile var x: Int = 0"))
    }

    @Test
    fun `a raw string that ends in a run of four quotes does not turn a later raw string into a comment`() {
        // Kotlin ends a raw string at the LAST quote of a run: the content of the first literal is `say "hi"`.
        assertEquals(
            listOf("SH1"),
            rules(main, "val s: String = \"\"\"say \"hi\"\"\"\" + \"\"\"/* not a comment\"\"\"", "@Volatile var x: Int = 0"),
        )
    }

    @Test
    fun `SH2 does not flag a comparison or an elvis on a volatile name`() {
        assertEquals(
            listOf("SH1"),
            rules(test, "@Volatile var n: Int = 0", "fun f(): Boolean { val m: Int = n ?: 0; return n == n - 1 || n >= m }"),
        )
    }

    // ---- source sets ----

    @Test
    fun `every test source set of the repository is classified as test and every main set as production`() {
        for (set in listOf("test", "commonTest", "jvmTest", "jvmFfmTest", "iosTest", "androidHostTest", "androidDeviceTest", "uiTest", "jvmSharedTest")) {
            assertTrue(SyncHygieneScanner.isTestSourceSet(set), set)
        }
        for (set in listOf("main", "commonMain", "jvmMain", "jvmFfm", "iosMain", "androidMain", "jvmShared")) {
            assertTrue(!SyncHygieneScanner.isTestSourceSet(set), set)
        }
    }

    // ---- baseline may only shrink ----

    @Test
    fun `the committed baseline never exceeds its introduction totals`() {
        // Ruling Q-6: 81 production + 292 test SH1; plan 3.2: 24 SH2 sites. SH3 gets its ceiling once its token list is
        // settled (finding S0-6 of round 1 may widen it in the introduction commit, the one time a baseline may grow).
        val (parsed: Map<String, Int>, bad: List<String>) = SyncHygieneScanner.parseBaseline(File("sync-hygiene-baseline.txt").readText())
        assertEquals(emptyList(), bad)
        val totals: Map<String, Int> = parsed.entries.groupBy({ entry ->
            val set: String = entry.key.substringAfter("/src/").substringBefore('/')
            val rule: String = entry.key.substringAfterLast(':')
            "$rule ${if (SyncHygieneScanner.isTestSourceSet(set)) "test" else "main"}"
        }, { it.value }).mapValues { it.value.sum() }
        val ceilings: Map<String, Int> = mapOf("SH1 main" to 81, "SH1 test" to 292, "SH2 test" to 24)
        for ((key, n) in totals.filterKeys { !it.startsWith("SH3") }) {
            val ceiling: Int = ceilings[key] ?: 0
            assertTrue(n <= ceiling, "$key totals $n, above the introduction total $ceiling: the baseline may never go up")
        }
    }

    @Test
    fun `every baseline line names a file that exists`() {
        val (parsed: Map<String, Int>, _) = SyncHygieneScanner.parseBaseline(File("sync-hygiene-baseline.txt").readText())
        val missing: List<String> = parsed.keys.map { it.substringBeforeLast(':') }.filterNot { File("..", it).isFile }
        assertEquals(emptyList(), missing, "an orphan line is never checked by any module's ratchet")
    }
}
