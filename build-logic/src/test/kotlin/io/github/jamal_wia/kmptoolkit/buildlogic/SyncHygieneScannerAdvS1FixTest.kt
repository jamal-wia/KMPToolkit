package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Round 1 fixer tests (unit S): the adjacent cases of every suspect the fixer repaired, positive and negative, so a
 * repair of the model cannot become a repair of one pattern (the breaker's own tests are the SuspectS* classes).
 */
class SyncHygieneScannerAdvS1FixTest {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun all(vararg files: Pair<String, String>): List<SyncHygieneViolation> =
        SyncHygieneScanner.scanModule(files.toList())

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        all(*files).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    // ---- S1: a long chain never crashes the scan; a realistic chain is still followed ----

    @Test
    fun `very long chains in the prefix and self assignment forms do not crash`() {
        val chain: String = (1..6000).joinToString(".") { "a$it" }
        assertEquals(emptyList(), rules("SH2", fake to cellFake, use to "++$chain"))
        assertEquals(emptyList(), rules("SH2", fake to cellFake, use to "$chain.clock = $chain.clock + 1"))
        assertEquals(emptyList(), rules("SH2", fake to cellFake, use to (1..6000).joinToString("?.") { "b$it" }))
        assertEquals(emptyList(), rules("SH2", fake to cellFake, use to "x" + "[0]".repeat(6000) + ".y"))
    }

    @Test
    fun `a realistic long chain is still followed`() {
        val chain: String = (1..60).joinToString(".") { "a$it" }
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "++$chain.clock"))
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "$chain.clock = $chain.clock + 1"))
    }

    // ---- S2: a type argument does not hide synchronized ----

    @Test
    fun `synchronized with nested type arguments counts and a similar name does not`() {
        assertEquals(listOf("$main:1"), rules("SH3", main to "val r = synchronized<List<Int>>(lock) { listOf(1) }"))
        assertEquals(emptyList(), rules("SH3", main to "val r = synchronizedList(xs)\nval s = unsynchronized(1)"))
        assertEquals(emptyList(), rules("SH3", "jvmTest/kotlin/p/T.kt" to "val r = synchronized<Int>(lock) { 1 }"))
    }

    // ---- S3: the bracketed annotation over several lines ----

    @Test
    fun `multi line bracketed volatile registers the name and honours its marker`() {
        val decl: String = "@[\n    JvmField\n    Volatile\n]\nvar x = 0"
        assertEquals(listOf("$use:1"), rules("SH2", fake to decl, use to "f.x++"))
        val marked: String = "// low-level-sync: hot-path - ok\n@[\n    JvmField\n    Volatile\n]\nvar x = 0"
        assertEquals(emptyList(), rules("SH1", main to marked))
        assertEquals(listOf("$main:1", "$main:2"), rules("SH1", main to "@[JvmField Volatile] var a = 0\n@Volatile var b = 0"))
    }

    @Test
    fun `a bracketed annotation without Volatile and an unclosed bracket are no hit`() {
        assertEquals(emptyList(), rules("SH1", main to "@[\n    JvmField\n    JvmStatic\n]\nvar x = 0"))
        assertEquals(emptyList(), rules("SH1", main to "val a = foo@[\n bar baz"))
    }

    // ---- S4: aliases ----

    @Test
    fun `an alias of the Volatile annotation counts as SH1 and registers the name`() {
        val decl: String = "import kotlin.concurrent.Volatile as Vol\n@Vol var x = 0\n@field:Vol var y = 0"
        assertEquals(listOf("$fake:2", "$fake:3"), rules("SH1", fake to decl))
        assertEquals(listOf("$use:1"), rules("SH2", fake to decl, use to "f.y++"))
        assertEquals(emptyList(), rules("SH1", main to "import foo.Bar as Vol\n@Vol var x = 0"))
    }

    @Test
    fun `an alias in a test source set counts for SH1 and not for SH3`() {
        assertEquals(emptyList(), rules("SH3", fake to "import kotlin.jvm.Synchronized as Sync\n@Sync fun f() {}"))
        assertEquals(listOf("$fake:2"), rules("SH1", fake to "import kotlin.jvm.Volatile as V\n@V var x = 0"))
    }

    @Test
    fun `imports ending in a semicolon behave like plain ones`() {
        assertEquals(listOf("$main:2"), rules("SH3", main to "import java.util.concurrent.Semaphore;\nval s = Semaphore(1)"))
        assertEquals(emptyList(), rules("SH3", main to "import kotlinx.coroutines.sync.Semaphore;\nval s = Semaphore(1)"))
    }

    @Test
    fun `an unrelated alias is not a primitive`() {
        assertEquals(emptyList(), rules("SH3", main to "import kotlin.collections.List as Guard\nval g: Guard<Int> = emptyList()"))
    }

    // ---- S5: a blanked name never lends the annotation to a neighbour ----

    @Test
    fun `a volatile declaration with a non identifier backtick name registers nothing`() {
        val decl: String = "@Volatile var `my cell` = 0 // low-level-sync: hot-path - ok\nvar other = 0"
        assertEquals(emptyList(), rules("SH2", fake to decl, use to "f.other++"))
    }

    @Test
    fun `an annotation followed by a plain declaration still registers it`() {
        val decl: String = "@Volatile\n@Suppress(\"x\")\nvar plain = 0 // low-level-sync: hot-path - ok"
        assertEquals(listOf("$use:1"), rules("SH2", fake to decl, use to "f.plain++"))
    }

    // ---- S6: a marker names one foreign statement ----

    @Test
    fun `a marker on a line with two statements is ambiguous and the cell statement stays a hit`() {
        val line: String = "fake.clock++; other.clock++ // sync-hygiene-ignore: SH2 not-a-cell Other"
        val v: List<SyncHygieneViolation> = all(fake to cellFake, use to line)
        assertEquals(listOf("SH-SUPPRESSION", "SH2"), v.map { it.rule }.sorted())
        assertTrue(v.single { it.rule == "SH-SUPPRESSION" }.message.contains("ambiguous"))
    }

    @Test
    fun `a line with two statements and no marker is one hit and a single statement marker still suppresses`() {
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "a.clock++; b.clock++"))
        val marked: String = "// sync-hygiene-ignore: SH2 not-a-cell Other\nother.clock++"
        assertEquals(emptyList(), all(fake to cellFake, use to marked))
    }

    // ---- S7 ----

    @Test
    fun `a self assignment on a longer left chain is still found when the chains match`() {
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "x.a.clock = x.a.clock + 1"))
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "x?.a.clock = x?.a.clock + 1"))
        assertEquals(emptyList(), rules("SH2", fake to cellFake, use to "x.a.clock = y.a.clock + 1"))
        assertEquals(emptyList(), rules("SH2", fake to cellFake, use to "x?.a.clock = a.clock + 1"))
    }

    // ---- S8: a statement broken over lines ----

    @Test
    fun `broken statements are one hit on their first line and a trailing marker covers them`() {
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "f.clock = f\n    .clock + 1"))
        assertEquals(listOf("$use:2"), rules("SH2", fake to cellFake, use to "fake\n    .clock += 1"))
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "f.clock =\n    f.clock + 1"))
        val marked: String = "f.clock = (\n    f.clock + 1 // sync-hygiene-ignore: SH2 not-a-cell Other\n)"
        assertEquals(emptyList(), all(fake to cellFake, use to marked))
        assertEquals(emptyList(), rules("SH2", fake to cellFake, use to "// sync-hygiene-ignore: SH2 guarded-by lock\nf.clock = (\n    f.clock + 1\n)"))
    }

    @Test
    fun `a statement inside a broken call is reported on its own line once`() {
        assertEquals(listOf("$use:2"), rules("SH2", fake to cellFake, use to "run(\n    f.clock++\n)"))
        assertEquals(emptyList(), rules("SH2", fake to cellFake, use to "val x = f\n    .clock\n    .toString()"))
        assertEquals(emptyList(), rules("SH2", fake to cellFake, use to "val r = 0\n    ..5"))
    }

    // ---- S9 ----

    @Test
    fun `a delegate broken after by and two delegated cells on one line are both registered`() {
        val decl: String = "class F {\n    var a: Int by\n\n        stateCell(0)\n    var b: Int by stateCell(1); var c: Int by stateCell(2)\n}"
        assertEquals(listOf("$use:1", "$use:2", "$use:3"), rules("SH2", fake to decl, use to "f.a++\nf.b++\nf.c++"))
    }

    // ---- S11 ----

    @Test
    fun `parenthesised operands of a self assignment`() {
        val head: String = "@Volatile var clock = 0 // low-level-sync: hot-path - ok\n"
        assertEquals(listOf("$fake:2"), rules("SH2", fake to head + "fun g() { clock = (clock - 1) * 2 }"))
        assertEquals(listOf("$fake:2"), rules("SH2", fake to head + "fun g() { clock = ((clock)) % 3 }"))
        assertEquals(emptyList(), rules("SH2", fake to head + "fun g() { clock = (clock) }"))
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "f.clock = (f.clock) + 1"))
    }

    // ---- S12: multi-dollar strings ----

    @Test
    fun `template code in a multi dollar string is code and a lone dollar brace is text`() {
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "val t = \$\$\"\"\"a \$\${fake.clock++} b\"\"\""))
        assertEquals(emptyList(), rules("SH2", fake to cellFake, use to "val t = \$\$\"a \${fake.clock++} b\""))
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "val t = \$\$\"a \$\${fake.clock++} b\""))
        // three dollars: only `$$${` starts a template, and a longer run keeps its extra dollars as text
        assertEquals(emptyList(), rules("SH2", fake to cellFake, use to "val t = \$\$\$\"a \$\${fake.clock++} b\""))
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "val t = \$\$\$\"a \$\$\${fake.clock++} b\""))
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "val t = \"a \${fake.clock++} b\""))
        assertEquals(listOf("$use:2"), rules("SH2", fake to cellFake, use to "val t = \"cost \$\"\nfake.clock++"))
    }

    // ---- S13: named arguments and initialisers are no assignment ----

    @Test
    fun `named arguments on their own lines and initialisers are no assignment`() {
        val head: String = "class A {\n    var count: Int by stateCell(0)\n"
        assertEquals(emptyList(), rules("SH2", fake to head + "    fun g() = copy(\n        count = count + 1,\n    )\n}"))
        assertEquals(emptyList(), rules("SH2", fake to head + "    fun g() = copy(a, count = count + 1)\n}"))
        assertEquals(emptyList(), rules("SH2", fake to head + "    fun g() { var count = count + 1 }\n}"))
        assertEquals(listOf("$fake:3"), rules("SH2", fake to head + "    fun g() { if (c) count = count + 1 }\n}"))
        assertEquals(listOf("$fake:3"), rules("SH2", fake to head + "    fun g() = run { count = count + 1 }\n}"))
        assertEquals(listOf("$fake:4"), rules("SH2", fake to head + "    fun g() {\n        count = count + 1\n    }\n}"))
    }

    // ---- S14: backtick identifiers ----

    @Test
    fun `a keyword named cell is registered and test names stay names`() {
        val decl: String = "class Fake { var `object`: Long by stateCell(0L) }"
        assertEquals(listOf("$use:1"), rules("SH2", fake to decl, use to "f.`object` += 1"))
        assertEquals(listOf("$use:1"), rules("SH2", fake to decl, use to "`it`.`object`++"))
        val names: String = "@Test fun `clock++ works`() {}\n@Test fun `f.clock += 1 is a test name`() {}\n" +
            "@Test fun `synchronized(x) is not a call`() {}\n@Test fun `clock`() {}"
        assertEquals(emptyList(), all(fake to cellFake, use to names))
        assertEquals(emptyList(), rules("SH3", main to "@Test fun `synchronized(x) is not a call`() {}"))
        assertEquals(emptyList(), rules("SH1", main to "fun `uses @Volatile in prose`() {}"))
    }

    @Test
    fun `an unclosed or line crossing backtick keeps the code after it`() {
        assertEquals(listOf("$use:2"), rules("SH2", fake to cellFake, use to "val a = `x\nfake.clock++"))
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "`a b`; fake.clock++"))
    }

    // ---- S15: one hit per occurrence ----

    @Test
    fun `a qualified primitive is one hit per occurrence however it is spelled`() {
        assertEquals(listOf("$main:1"), rules("SH3", main to "val a = java.util.concurrent.atomic.AtomicInteger(0)"))
        assertEquals(listOf("$main:1"), rules("SH3", main to "val a = kotlin.concurrent.atomics.AtomicReference<Int>(0)"))
        assertEquals(
            listOf("$main:1", "$main:1"),
            rules("SH3", main to "val a = kotlin.concurrent.atomics.AtomicInt(0) to kotlin.concurrent.atomics.AtomicLong(1)"),
        )
        assertEquals(listOf("$main:1"), rules("SH3", main to "val a = kotlin.concurrent.atomics.thing(0)"))
        assertEquals(listOf("$main:1", "$main:1"), rules("SH3", main to "val a = AtomicInt(0) to AtomicInt(1)"))
    }
}
