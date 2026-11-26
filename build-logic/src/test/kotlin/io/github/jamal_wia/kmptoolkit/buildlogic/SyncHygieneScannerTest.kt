package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Positive and negative samples for every rule, the stripping of comments and strings, the suppression
 * window and the ratchet of [SyncHygieneScanner]. The samples are the contract of
 * plans/volatile-replacement.md section 3.3 and its rulings (Q-6, corrections 7 and 8), not a copy of
 * what the regexes happen to match.
 */
class SyncHygieneScannerTest {

    private val main: String = "commonMain/kotlin/p/A.kt"
    private val test: String = "jvmTest/kotlin/p/A.kt"

    private fun rules(path: String, vararg lines: String): List<String> =
        SyncHygieneScanner.scan(path, lines.joinToString("\n")).map { it.rule }

    // ---- SH1 ----

    @Test
    fun `SH1 flags the annotation in main and in test source sets`() {
        assertEquals(listOf("SH1"), rules(main, "@Volatile var x: Int = 0"))
        assertEquals(listOf("SH1"), rules(test, "@Volatile var x: Int = 0"))
        assertEquals(listOf("SH1"), rules("test/kotlin/A.kt", "@Volatile var x: Int = 0"))
    }

    @Test
    fun `SH1 flags the qualified and use-site forms`() {
        assertEquals(listOf("SH1"), rules(main, "@kotlin.concurrent.Volatile var x: Int = 0"))
        assertEquals(listOf("SH1"), rules(main, "@kotlin.jvm.Volatile var x: Int = 0"))
        assertEquals(listOf("SH1"), rules(main, "@field:Volatile var x: Int = 0"))
    }

    @Test
    fun `SH1 flags JvmField plus Volatile on one line once`() {
        assertEquals(listOf("SH1"), rules(main, "@JvmField @Volatile var x: Int = 0"))
    }

    @Test
    fun `SH1 flags the annotation on the line above the property`() {
        assertEquals(listOf("SH1"), rules(main, "@Volatile", "private var x: Int = 0"))
    }

    @Test
    fun `SH1 does not count a comment a KDoc a block comment or a string`() {
        assertEquals(emptyList(), rules(main, "// a @Volatile field was here"))
        assertEquals(emptyList(), rules(main, "/**", " * Not @Volatile any more.", " */", "val x: Int = 0"))
        assertEquals(emptyList(), rules(main, "/* @Volatile /* nested @Volatile */ still comment @Volatile */ val x = 1"))
        assertEquals(emptyList(), rules(main, "val s: String = \"@Volatile\""))
        assertEquals(emptyList(), rules(main, "val s: String = \"\"\"", "@Volatile", "\"\"\""))
        assertEquals(emptyList(), rules(main, "val c: Char = '\"'; val t: String = \"@Volatile\""))
        assertEquals(emptyList(), rules(main, "import kotlin.concurrent.Volatile"))
    }

    @Test
    fun `an annotation inside a string template expression is code`() {
        assertEquals(listOf("SH1"), rules(main, "val s: String = \"a \${ @Volatile 1 } b\""))
    }

    @Test
    fun `code after a string that contains a comment marker is still scanned`() {
        assertEquals(listOf("SH1"), rules(main, "val u: String = \"http://x\"; @Volatile var x: Int = 0"))
    }

    @Test
    fun `stripping keeps the line structure`() {
        val text: String = "a /* x\ny */ b \"s\ntail\"\n'\\n' c // z\n\"\"\"r\nr\"\"\" d"
        val stripped: String = SyncHygieneScanner.stripNonCode(text)
        assertEquals(text.lines().size, stripped.lines().size)
        assertEquals(text.length, stripped.length)
        assertTrue(stripped.lines().first().startsWith("a "))
    }

    // ---- suppression window ----

    @Test
    fun `a low-level-sync comment on the same line or one to three lines above suppresses SH1`() {
        val note: String = "// low-level-sync: blocking-thread - the caller blocks and cannot suspend"
        assertEquals(emptyList(), rules(main, "@Volatile var x: Int = 0 $note"))
        assertEquals(emptyList(), rules(main, note, "@Volatile var x: Int = 0"))
        assertEquals(emptyList(), rules(main, note, "// more", "// more", "@Volatile var x: Int = 0"))
    }

    @Test
    fun `a low-level-sync comment four lines above does not suppress`() {
        val note: String = "// low-level-sync: blocking-thread - the caller blocks and cannot suspend"
        assertEquals(listOf("SH1"), rules(main, note, "// 1", "// 2", "// 3", "@Volatile var x: Int = 0"))
    }

    @Test
    fun `a malformed low-level-sync comment is a violation of its own and suppresses nothing`() {
        assertEquals(
            listOf("SH-SUPPRESSION", "SH1"),
            rules(main, "// low-level-sync: whatever - because", "@Volatile var x: Int = 0").sorted(),
        )
        assertEquals(
            listOf("SH-SUPPRESSION", "SH1"),
            rules(main, "// low-level-sync: blocking-thread", "@Volatile var x: Int = 0").sorted(),
        )
        assertEquals(
            listOf("SH-SUPPRESSION", "SH1"),
            rules(main, "// low-level-sync:", "@Volatile var x: Int = 0").sorted(),
        )
    }

    // ---- SH2 ----

    @Test
    fun `SH2 flags every read-modify-write form on a volatile name`() {
        val forms: List<String> = listOf("x++", "x--", "++x", "--x", "x += 1", "x -= 1", "x = x + 1", "x = x - 1", "this.x++")
        for (form in forms) {
            assertEquals(listOf("SH1", "SH2"), rules(test, "@Volatile var x: Int = 0", "fun f() { $form }").sorted(), form)
        }
    }

    @Test
    fun `SH2 flags the self-assignment of a collection`() {
        assertEquals(
            listOf("SH1", "SH2"),
            rules(test, "@Volatile var list: List<Int> = emptyList()", "fun f() { list = list + 1 }").sorted(),
        )
    }

    @Test
    fun `SH2 reads a name declared on a later line than the annotation`() {
        assertEquals(
            listOf("SH1", "SH2"),
            rules(test, "@Volatile", "// note", "private var x: Int = 0", "fun f() { x++ }").sorted(),
        )
    }

    @Test
    fun `SH2 flags a name declared by stateCell`() {
        assertEquals(listOf("SH2"), rules(test, "var budget: Int by stateCell(3)", "fun f() { budget-- }"))
        assertEquals(listOf("SH2"), rules(test, "var budget by stateCell(3)", "fun f() { budget = budget - 1 }"))
    }

    @Test
    fun `SH2 does not flag plain assignment reads or other names`() {
        assertEquals(listOf("SH1"), rules(test, "@Volatile var x: Int = 0", "fun f() { x = 5; val y = x + 1; other++; xx++; x == x - 1 }"))
        assertEquals(emptyList(), rules(test, "var count: Int = 0", "fun f() { count++ }"))
        assertEquals(emptyList(), rules(test, "var x: Int by stateCell(3)", "fun f() { x = 4 }"))
    }

    @Test
    fun `SH2 is suppressed only by sync-hygiene-ignore with guarded-by and a lock name`() {
        val decl: String = "@Volatile var x: Int = 0 // low-level-sync: blocking-thread - test fake guarded below"
        assertEquals(
            emptyList(),
            rules(test, decl, "fun f() = synchronized(lock) {", "// sync-hygiene-ignore: SH2 guarded-by lock", "x++ }"),
        )
        assertEquals(
            listOf("SH-SUPPRESSION", "SH2"),
            rules(test, decl, "// sync-hygiene-ignore: SH2 because", "x++").sorted(),
        )
        assertEquals(
            listOf("SH-SUPPRESSION", "SH2"),
            rules(test, decl, "// sync-hygiene-ignore: SH1 guarded-by lock", "x++").sorted(),
        )
        // A low-level-sync note does not cover a read-modify-write.
        assertEquals(listOf("SH2"), rules(test, decl, "x++"))
    }

    // ---- SH3 ----

    @Test
    fun `SH3 flags each primitive in production source sets`() {
        val samples: List<String> = listOf(
            "synchronized(lock) { }", "@Synchronized fun f() {}", "val l = ReentrantLock()", "val l = newReentrantLock()",
            "val a = AtomicReference<Int>(1)", "val a = AtomicBoolean(false)", "val a = AtomicInteger(0)",
            "val a = AtomicLong(0)", "val a = AtomicInt(0)", "val a = kotlin.concurrent.atomics.AtomicInt(0)",
            "val l = CountDownLatch(1)",
        )
        for (sample in samples) assertTrue("SH3" in rules(main, sample), sample)
    }

    @Test
    fun `SH3 ignores test source sets comments strings and imports`() {
        assertEquals(emptyList(), rules(test, "synchronized(lock) { }", "val l = CountDownLatch(1)"))
        assertEquals(emptyList(), rules(main, "// synchronized(lock) { }", "val s = \"CountDownLatch\"", "import java.util.concurrent.CountDownLatch"))
        assertEquals(emptyList(), rules("test/kotlin/A.kt", "val l = CountDownLatch(1)"))
    }

    @Test
    fun `SH3 is suppressed by a low-level-sync comment`() {
        assertEquals(
            emptyList(),
            rules(main, "// low-level-sync: native-callback - the upcall cannot suspend", "val a = AtomicBoolean(false)"),
        )
    }

    @Test
    fun `SH3 does not flag lookalike names`() {
        assertEquals(emptyList(), rules(main, "val a = AtomicReferenceHolder", "val d = Semaphore(1)", "val e = MyNSLockFoo()", "val b = synchronizedFoo(1)", "val c = MyReentrantLockHolder()"))
    }

    @Test
    fun `a bare Semaphore counts only where the JVM one is imported`() {
        assertEquals(
            listOf("SH3", "SH3"),
            rules(main, "import java.util.concurrent.Semaphore", "val s: Semaphore = Semaphore(1)"),
        )
        assertEquals(
            emptyList(),
            rules(main, "import kotlinx.coroutines.sync.Semaphore", "val s: Semaphore = Semaphore(1)"),
        )
        assertEquals(emptyList(), rules(main, "val s: Semaphore = Semaphore(1)"))
        assertEquals(
            emptyList(),
            rules(main, "import java.util.concurrent.*", "import kotlinx.coroutines.sync.Semaphore", "val s = Semaphore(1)"),
        )
    }

    @Test
    fun `SH2 finds a stateCell with nested generics in its type argument`() {
        assertEquals(
            listOf("SH2"),
            rules("jvmTest/kotlin/p/A.kt", "var m by stateCell<Map<String, List<Int>>>(emptyMap())", "fun f() { m += 1 }"),
        )
    }

    // ---- ratchet and baseline ----

    @Test
    fun `the committed baseline never exceeds the SH3 total of its re-measurement`() {
        // Decision D-8: SH3 grew once, from 125 to 147 production hits (43 lines), when the vocabulary widened to the
        // iOS locks, the other JVM locks and latches, the Atomic arrays and updaters and java.util.concurrent.Semaphore, and
        // when sample and storage-ios-harness came under the scan. From here the SH3 total may only go down.
        val (parsed: Map<String, Int>, bad: List<String>) =
            SyncHygieneScanner.parseBaseline(java.io.File("sync-hygiene-baseline.txt").readText())
        assertEquals(emptyList(), bad)
        val sh3: Map<String, Int> = parsed.filterKeys { it.endsWith(":SH3") }
        assertTrue(sh3.values.sum() <= 147, "SH3 totals ${sh3.values.sum()}, above the re-measured total 147: the baseline may never go up")
        assertTrue(sh3.size <= 43, "SH3 has ${sh3.size} baseline lines, above the re-measured 43")
        val inTestSet: List<String> = sh3.keys.filter { SyncHygieneScanner.isTestSourceSet(it.substringAfter("/src/").substringBefore('/')) }
        assertEquals(emptyList(), inTestSet, "SH3 is a production-only rule: a test-set line can never be matched")
    }

    private fun violation(rule: String, line: Int): SyncHygieneViolation = SyncHygieneViolation("jvmTest/kotlin/p/A.kt", line, rule, "m")

    @Test
    fun `counts group per file and rule and leave suppression violations out`() {
        val counts: Map<String, Int> = SyncHygieneScanner.counts(
            "mod",
            listOf(violation("SH1", 1), violation("SH1", 4), violation("SH2", 9), violation(SyncHygieneScanner.SUPPRESSION_RULE, 2)),
        )
        assertEquals(mapOf("mod/src/jvmTest/kotlin/p/A.kt:SH1" to 2, "mod/src/jvmTest/kotlin/p/A.kt:SH2" to 1), counts)
    }

    @Test
    fun `the baseline parses and rejects malformed and repeated lines`() {
        val (map: Map<String, Int>, bad: List<String>) = SyncHygieneScanner.parseBaseline(
            "# c\n\nm/src/jvmTest/A.kt:SH1:3\nm/src/jvmTest/A.kt:SH1:3\nm/src/x:SH9:1\nm/src/jvmTest/B.kt:SH3:0\nnonsense\n",
        )
        assertEquals(mapOf("m/src/jvmTest/A.kt:SH1" to 3), map)
        assertEquals(4, bad.size)
    }

    @Test
    fun `the ratchet fails on a higher count and on a lower count and passes on an equal one`() {
        val key: String = "m/src/jvmTest/kotlin/p/A.kt:SH1"
        val hits: List<SyncHygieneViolation> = listOf(violation("SH1", 3))
        assertEquals(emptyList(), SyncHygieneScanner.ratchet("m", mapOf(key to 1), mapOf(key to 1), hits))
        val higher: List<String> = SyncHygieneScanner.ratchet("m", mapOf(key to 2), mapOf(key to 1), hits)
        assertEquals(1, higher.size)
        assertTrue("baseline allows 1" in higher.single())
        val lower: List<String> = SyncHygieneScanner.ratchet("m", mapOf(key to 1), mapOf(key to 2), hits)
        assertTrue("lower its baseline line to $key:1" in lower.single())
        val gone: List<String> = SyncHygieneScanner.ratchet("m", emptyMap(), mapOf(key to 2), emptyList())
        assertTrue("remove its baseline line" in gone.single())
    }

    @Test
    fun `the ratchet reads only its own module's lines`() {
        val other: Map<String, Int> = mapOf("other/src/jvmTest/A.kt:SH1" to 5)
        assertEquals(emptyList(), SyncHygieneScanner.ratchet("m", emptyMap(), other, emptyList()))
    }

    @Test
    fun `a new hit with no baseline line fails`() {
        val key: String = "m/src/jvmTest/kotlin/p/A.kt:SH2"
        val problems: List<String> = SyncHygieneScanner.ratchet("m", mapOf(key to 1), emptyMap(), listOf(violation("SH2", 7)))
        assertEquals(1, problems.size)
        assertTrue("lines 7" in problems.single())
    }
}
