package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit S, round 1, character catalogue (lexer-adversary angle). Each test names the contract sentence it checks
 * (SyncHygieneScanner KDoc and CONTRIBUTING.md SH1-SH3 table). Pure functions on in-memory text: deterministic, no
 * clock, no files.
 */
class SyncHygieneScannerAdvS1Test {

    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun scan(vararg files: Pair<String, String>): List<SyncHygieneViolation> =
        SyncHygieneScanner.scanModule(files.toList())

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        scan(*files).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    private fun crossSh2(vararg lines: String): List<String> =
        rules("SH2", fake to cellFake, use to lines.joinToString("\n"))

    private fun hit(line: Int): List<String> = listOf("$use:$line")

    // ---------------------------------------------------------------- 1. SH2 misses (stated scope)

    /** "any receiver chain: a.b, f(), xs[0], a!!" */
    @Test
    fun `S1-01 long receiver chain with calls and indexes`() {
        assertEquals(hit(1), crossSh2("a.b().c[2].d!!.clock++"))
        assertEquals(hit(1), crossSh2("a.b(x, y).c.clock += 3"))
    }

    /** "any receiver chain: ... f()" with a generic call receiver. */
    @Test
    fun `S1-02 generic call receiver`() {
        assertEquals(hit(1), crossSh2("make<Int>().clock++"))
        assertEquals(hit(1), crossSh2("make<Map<String, Int>>().clock += 1"))
    }

    /** "a receiver on the previous line". */
    @Test
    fun `S1-03 receiver on the previous line`() {
        assertEquals(listOf("$use:2"), crossSh2("fake", "    .clock += 1"))
        assertEquals(listOf("$use:3"), crossSh2("fake", "    // note", "    .clock++"))
    }

    /** "comments between tokens": a block comment inside the statement must not hide it. */
    @Test
    fun `S1-04 block comment between tokens`() {
        assertEquals(hit(1), crossSh2("fake /* c */ .clock += 1"))
        assertEquals(hit(1), crossSh2("fake.clock /* c */ += 1"))
        assertEquals(hit(1), crossSh2("fake.clock = /* c */ fake.clock + 1"))
        assertEquals(hit(1), crossSh2("fake.clock = fake.clock /* c */ + 1"))
        assertEquals(hit(1), crossSh2("fake./* c */clock++"))
    }

    /** "the self-assignment may break after =": also with a trailing comment on the first line. */
    @Test
    fun `S1-05 self assignment broken after equals with trailing comment`() {
        assertEquals(hit(1), crossSh2("fake.clock = // why", "    fake.clock + 1"))
        assertEquals(hit(1), crossSh2("fake.clock =", "    // why", "    fake.clock + 1"))
    }

    /** "`@field:Volatile`" use-site forms register the declared name. */
    @Test
    fun `S1-06 use site volatile forms register the name`() {
        for (ann in listOf("@field:Volatile", "@get:Volatile", "@set:Volatile", "@field:kotlin.jvm.Volatile", "@[Volatile]", "@field:[Volatile]")) {
            val decl = "$ann var tick: Int = 0"
            assertEquals(hit(1), rules("SH2", fake to decl, use to "f.tick++"), ann)
        }
    }

    /** "the declaration may start up to three lines below the annotation". */
    @Test
    fun `S1-07 volatile declaration three lines below`() {
        val decl = listOf("@Volatile", "@JvmField", "@Suppress(\"x\")", "var tick: Int = 0").joinToString("\n")
        assertEquals(hit(1), rules("SH2", fake to decl, use to "f.tick++"))
    }

    /** Generic delegate forms. */
    @Test
    fun `S1-08 state cell generic delegates`() {
        for (d in listOf(
            "var m: Map<String, List<Int>> by stateCell<Map<String, List<Int>>>(emptyMap())",
            "var m: Int by test.stateCell<Int>(0)",
            "var m: Int by stateCell (0)",
            "var m: Int by stateCell < Int > (0)",
        )) {
            assertEquals(hit(1), rules("SH2", fake to d, use to "f.m++"), d)
        }
    }

    /** Accessor forms: "a block getter get() { return xCell.value } too", with a typed getter. */
    @Test
    fun `S1-09 accessor getter shapes`() {
        val shapes: List<String> = listOf(
            "var n: Int\n    get() = cell.value\n    set(v) { cell.value = v }",
            "var n: Int\n    get(): Int = cell.value\n    set(v) { cell.value = v }",
            "var n: Int\n    get() { return cell.value }\n    set(v) { cell.value = v }",
            "var n: Int\n    get() {\n        return cell.value\n    }\n    set(v) { cell.value = v }",
            "var n: Int get() = (cell.value)",
            "var n: Int get() = cell.value.count",
            "var n: Int\n    get() =\n        cell.value",
            "private var n: Int\n    get() = this.cell.value\n    private set(v) { cell.value = v }",
            "var n: Int\n    set(v) { cell.value = v }\n    get() = cell.value",
        )
        for (s in shapes) {
            assertEquals(hit(1), rules("SH2", fake to "class F {\n$s\n}", use to "f.n++"), s)
        }
    }

    /** "in any file of the module" for main and test sets of one module. */
    @Test
    fun `S1-10 main declaration used from test and test declaration used from main`() {
        assertEquals(listOf("$use:1"), rules("SH2", main to cellFake, use to "f.clock++"))
        assertEquals(listOf("$main:1"), rules("SH2", fake to cellFake, main to "f.clock++"))
    }

    /** "this@Outer" and nested qualified receivers. */
    @Test
    fun `S1-11 nested class and labelled this`() {
        assertEquals(hit(2), crossSh2("class Out { inner class In {", "    fun f() { this@Out.clock++ } } }"))
        assertEquals(hit(1), crossSh2("Outer.Inner.instance.clock += 1"))
    }

    // ---------------------------------------------------------------- 2. SH2 false positives

    /** "in any other file only the qualified form counts, never a bare name". */
    @Test
    fun `S1-12 local shadow in another file is not a hit`() {
        assertEquals(emptyList(), crossSh2("var clock = 0", "clock++", "clock += 2", "clock = clock + 1", "this.clock++"))
    }

    /** "comments, string literals, raw strings blanked": text of the pattern inside them never counts. */
    @Test
    fun `S1-13 strings raw strings and kdoc never count`() {
        val text = listOf(
            "val a = \"fake.clock++\"",
            "val b = \"\"\"",
            "    fake.clock += 1",
            "\"\"\"",
            "/** fake.clock++ */",
            "// fake.clock--",
            "val c = \"x\${1}fake.clock++\"",
        ).joinToString("\n")
        assertEquals(emptyList(), crossSh2(text))
    }

    /** Template code inside a raw string IS code: `${fake.clock++}` is a real RMW. */
    @Test
    fun `S1-14 template expression in raw string is code`() {
        val text = "val s = \"\"\"value=\${fake.clock++}\"\"\""
        assertEquals(hit(1), crossSh2(text))
        assertEquals(hit(1), crossSh2("val s = \"value=\${fake.clock += 1}\""))
    }

    /** "a marker that covers no hit is itself a violation (stale)". */
    @Test
    fun `S1-15 stale not-a-cell marker fails and a used one suppresses`() {
        val stale = scan(fake to cellFake, use to "// sync-hygiene-ignore: SH2 not-a-cell Other\nval x = 1")
        assertEquals(listOf("SH-SUPPRESSION"), stale.map { it.rule })
        val used = scan(fake to cellFake, use to "// sync-hygiene-ignore: SH2 not-a-cell Other\nother.clock++")
        assertEquals(emptyList(), used)
    }

    // ---------------------------------------------------------------- 3. SH3

    private fun sh3(vararg lines: String): List<String> =
        rules("SH3", main to lines.joinToString("\n"))

    /** "SH3 (non-test source sets only)" and the D-8 vocabulary. */
    @Test
    fun `S1-17 every listed primitive is found in a production file`() {
        val primitives: List<String> = listOf(
            "val l = ReentrantLock()", "val l = java.util.concurrent.locks.ReentrantLock()", "val l = newReentrantLock()",
            "val a = AtomicInteger(0)", "val a = AtomicLong()", "val a = AtomicBoolean()", "val a = AtomicReference<Int>(1)",
            "val a = AtomicInt(0)", "val a = AtomicIntArray(3)", "val a = AtomicLongArray(3)", "val a = AtomicReferenceArray<Int>(3)",
            "val a = AtomicIntegerFieldUpdater.newUpdater(A::class.java, \"x\")", "val a = AtomicArray<Int>(3) { 0 }",
            "val a: kotlin.concurrent.atomics.Foo", "val c = CountDownLatch(1)", "val l = ReentrantReadWriteLock()",
            "val l = StampedLock()", "val b = CyclicBarrier(2)", "val p = Phaser()", "val s = java.util.concurrent.Semaphore(1)",
            "val l = NSLock()", "val l = NSRecursiveLock()", "val l = NSCondition()", "val l = NSConditionLock()",
            "pthread_mutex_lock(m)", "pthread_rwlock_rdlock(m)", "pthread_cond_wait(c, m)", "pthread_spin_lock(s)",
            "objc_sync_enter(x)", "os_unfair_lock_lock(l)", "dispatch_semaphore_wait(s, t)", "val a = AtomicMarkableReference(1, true)",
            "val a = AtomicStampedReference(1, 0)", "val a = LongAdder()", "val a = DoubleAdder()", "val a = LongAccumulator(f, 0)",
            "val a = DoubleAccumulator(f, 0.0)", "@Synchronized fun f() {}", "@kotlin.jvm.Synchronized fun f() {}",
            "@set:Synchronized var x = 0", "synchronized(lock) { }", "kotlin.synchronized(lock) { }",
        )
        for (p in primitives) assertEquals(listOf("$main:1"), sh3(p), p)
    }

    /** The same primitive in test source sets is not an SH3 hit ("production source sets only"). Control: main hits. */
    @Test
    fun `S1-18 test source sets are exempt from SH3 and main is not`() {
        val text = "val l = ReentrantLock()"
        for (set in listOf("commonTest", "jvmTest", "androidHostTest", "iosTest", "test", "androidInstrumentedTest", "jvmSharedTest")) {
            assertEquals(emptyList(), rules("SH3", "$set/kotlin/p/X.kt" to text), set)
        }
        for (set in listOf("commonMain", "jvmMain", "androidMain", "iosMain", "main", "jvmShared", "jvmFfm")) {
            assertEquals(listOf("$set/kotlin/p/X.kt:1"), rules("SH3", "$set/kotlin/p/X.kt" to text), set)
        }
    }

    /** "also a primitive imported under an alias counts every use of the alias". */
    @Test
    fun `S1-19 alias import counts each use`() {
        val text = listOf(
            "import java.util.concurrent.locks.ReentrantLock as Guard",
            "import java.util.concurrent.atomic.AtomicInteger as Ai",
            "val g = Guard()",
            "val h: Guard = Guard()",
            "val a = Ai(0)",
            "val s = \"Guard\"",
        ).joinToString("\n")
        // lines 3 (1), 4 (2), 5 (1); the string on line 6 is blanked
        assertEquals(listOf("$main:3", "$main:4", "$main:4", "$main:5"), rules("SH3", main to text))
    }

    /** "a bare Semaphore only in a file that imports it; kotlinx.coroutines' one is a high-level tool". */
    @Test
    fun `S1-20 semaphore import disambiguation`() {
        val java = "import java.util.concurrent.Semaphore\nval s = Semaphore(1)"
        val star = "import java.util.concurrent.*\nval s = Semaphore(1)"
        val coroutines = "import kotlinx.coroutines.sync.Semaphore\nval s = Semaphore(1)"
        val coroutinesStar = "import kotlinx.coroutines.sync.*\nval s = Semaphore(1)"
        val none = "val s = Semaphore(1)"
        assertEquals(listOf("$main:2"), rules("SH3", main to java))
        assertEquals(listOf("$main:2"), rules("SH3", main to star))
        assertEquals(emptyList(), rules("SH3", main to coroutines))
        assertEquals(emptyList(), rules("SH3", main to coroutinesStar))
        assertEquals(emptyList(), rules("SH3", main to none))
    }

    /** "// low-level-sync: <category> - <reason> on the same line or within the three lines above". */
    @Test
    fun `S1-21 marker placement window`() {
        val m = "// low-level-sync: hot-path - measured"
        assertEquals(emptyList(), sh3("val l = ReentrantLock() $m"))
        assertEquals(emptyList(), sh3(m, "val l = ReentrantLock()"))
        assertEquals(emptyList(), sh3(m, "", "", "val l = ReentrantLock()"))
        assertEquals(listOf("$main:5"), sh3(m, "", "", "", "val l = ReentrantLock()"))
        assertEquals(listOf("$main:1"), sh3("val l = ReentrantLock()", m))
    }

    /** "a malformed one is itself a violation": category and reason are both required. */
    @Test
    fun `S1-22 malformed low level markers`() {
        for (m in listOf(
            "// low-level-sync: hot-path",
            "// low-level-sync: hot-path -",
            "// low-level-sync: hot-path - ",
            "// low-level-sync: whatever - reason",
            "// low-level-sync: - reason",
            "// low-level-sync:",
            "// low-level-sync: hot-path -- double dash",
            "// low-level-sync: Hot-Path - reason",
        )) {
            val v = scan(main to "$m\nval l = ReentrantLock()")
            assertTrue(v.any { it.rule == "SH-SUPPRESSION" }, "no suppression violation for '$m': $v")
            assertTrue(v.any { it.rule == "SH3" }, "malformed marker still suppressed for '$m': $v")
        }
    }

    /** "Suppression markers are read only from real // line comments": a marker in a string is not a marker. */
    @Test
    fun `S1-23 marker text inside strings and block comments does not suppress`() {
        val m = "// low-level-sync: hot-path - measured"
        assertEquals(listOf("$main:2"), sh3("val s = \"$m\"", "val l = ReentrantLock()"))
        assertEquals(listOf("$main:2"), sh3("/* $m */", "val l = ReentrantLock()"))
        assertEquals(listOf("$main:3"), sh3("val s = \"\"\"", "$m", "\"\"\"; val l = ReentrantLock()"))
    }

    // ---------------------------------------------------------------- 4. SH1 in every source set

    /** "SH1 (every source set)". Control: marker suppresses. */
    @Test
    fun `S1-24 volatile in every source set and its suppression`() {
        for (set in listOf("commonMain", "commonTest", "jvmTest", "androidHostTest", "iosTest", "iosMain", "test", "main", "jvmSharedTest")) {
            val path = "$set/kotlin/p/X.kt"
            assertEquals(listOf("$path:1"), rules("SH1", path to "@Volatile var x = 0"), set)
            assertEquals(emptyList(), rules("SH1", path to "@Volatile var x = 0 // low-level-sync: hot-path - ok"), set)
        }
    }

    /** "SH1: also `@kotlin.concurrent.Volatile`, `@kotlin.jvm.Volatile`, use-site forms, bracketed form". */
    @Test
    fun `S1-25 every volatile spelling in the contract`() {
        for (a in listOf(
            "@Volatile", "@kotlin.concurrent.Volatile", "@kotlin.jvm.Volatile", "@field:Volatile", "@field:kotlin.jvm.Volatile",
            "@[JvmField Volatile]", "@[Volatile JvmField]", "@JvmField @Volatile", "@get:Volatile", "@[JvmField kotlin.jvm.Volatile]",
        )) {
            assertEquals(listOf("$main:1"), rules("SH1", main to "$a var x = 0"), a)
        }
    }

    // ---------------------------------------------------------------- 5. lexer

    /** Nested block comments (Kotlin nests them). */
    @Test
    fun `S1-26 nested block comments`() {
        val text = "/* a /* b */ fake.clock++ */ val x = 1\nfake.clock++"
        assertEquals(listOf("$use:2"), rules("SH2", fake to cellFake, use to text))
    }

    /** Character literals holding a quote, a brace or a backtick must not open a string, comment or template. */
    @Test
    fun `S1-27 char literals with quote brace backtick and slash`() {
        val text = listOf(
            "val a = '\"'", "val b = '\\''", "val c = '`'", "val d = '{'", "val e = '}'", "val f = '/'",
            "val g = '\\\\'", "val h = '\\u0041'", "fake.clock++",
        ).joinToString("\n")
        assertEquals(listOf("$use:9"), rules("SH2", fake to cellFake, use to text))
    }

    /** Nested strings in templates, with braces and quotes in them. */
    @Test
    fun `S1-28 nested templates`() {
        val text = listOf(
            "val a = \"x \${ \"}\" } y\"",
            "val b = \"x \${ listOf(1).map { it + 1 } } y\"",
            "val c = \"\"\"x \${ \"\"\"}\"\"\" } y\"\"\"",
            "fake.clock++",
        ).joinToString("\n")
        assertEquals(listOf("$use:4"), rules("SH2", fake to cellFake, use to text))
    }

    /** Keyword and backtick inside a template are handled. */
    @Test
    fun `S1-29 backtick test name does not blank following code`() {
        val text = listOf(
            "@Test fun `a name with \"quote and /* and // and \${x}`() {",
            "    fake.clock++",
            "}",
        ).joinToString("\n")
        assertEquals(listOf("$use:2"), rules("SH2", fake to cellFake, use to text))
    }
}
