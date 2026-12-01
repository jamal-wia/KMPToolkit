package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Fixer tests of unit S round 2 (the scanner now runs on the tokens of [SyncHygieneTokenizer], decision D-26): the neighbours of
 * the 18 repaired suspects, the typealias guard that replaces the rejected S15, and inputs that must never crash the scan.
 * Each group names the sentence of the `SyncHygieneScanner` KDoc or of the CONTRIBUTING SH1-SH3 rows it checks.
 */
class SyncHygieneScannerAdvS2FixTest {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }

    // ---- B: SH1 and SH3 neighbours ("use-site forms with or without a space", "bracketed", "not a similar name") ----

    @Test
    fun `similar annotation names are no hits`() {
        assertEquals(emptyList(), rules("SH1", main to "@field:JvmField var a = 0\n@[JvmField] var b = 0\n@Volatile2 var c = 0\n@VolatileX var d = 0"))
        assertEquals(emptyList(), rules("SH3", main to "@SynchronizedX fun f() {}\n@get:JvmName(\"a\") val b = 1"))
    }

    @Test
    fun `bracketed and use site Volatile with spaces are hits`() {
        assertEquals(listOf("Main.kt:1", "Main.kt:2"), rules("SH1", main to "@field : Volatile var x = 0\n@[ JvmField \n Volatile ] var y = 0"))
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "@[kotlin.concurrent.Volatile] var z = 0"))
    }

    @Test
    fun `synchronized as a comparison is no hit and a lone angle bracket at the end of the file does not throw`() {
        assertEquals(emptyList(), rules("SH3", main to "val b = synchronized < limit"))
        assertEquals(emptyList(), rules("SH3", main to "val c = synchronized<"))
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "val d = synchronized (lock) { 1 }"))
        assertEquals(emptyList(), rules("SH3", main to "val d = synchronized\n(lock)"))
    }

    @Test
    fun `a qualified Semaphore with spaces around the dots counts once`() {
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "val s = java . util . concurrent . Semaphore(1)"))
    }

    @Test
    fun `a kotlinx Semaphore import written with spaces keeps a bare Semaphore uncounted`() {
        val source = "import java.util.concurrent.Semaphore\nimport kotlinx . coroutines . sync . Semaphore\nval s = Semaphore(1)"
        assertEquals(emptyList(), rules("SH3", main to source))
        assertEquals(listOf("Main.kt:2"), rules("SH3", main to "import java.util.concurrent.Semaphore\nval s = Semaphore(1)"))
    }

    @Test
    fun `an import line is never a hit but code after its semicolon is`() {
        assertEquals(emptyList(), rules("SH3", main to "import a.b.ReentrantLock\nval x = 1"))
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "import a.b.ReentrantLock; val l = ReentrantLock()"))
    }

    // ---- C: the typealias guard (S15 REJECTED: the contract names the import alias only) ----

    @Test
    fun `a typealias of Volatile is one SH1 hit at the typealias and a marker covers it`() {
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "typealias V = kotlin.concurrent.Volatile"))
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "typealias V = Volatile"))
        assertEquals(emptyList(), rules("SH1", main to "// low-level-sync: hot-path - declares the alias only\ntypealias V = kotlin.concurrent.Volatile"))
    }

    @Test
    fun `a use of a typealias of Volatile is the stated limit and gives no hit`() {
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "typealias V = kotlin.concurrent.Volatile\n@V var x = 0"))
    }

    @Test
    fun `a typealias of Synchronized is one SH3 hit and one of a primitive is still exactly one`() {
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "typealias S = kotlin.jvm.Synchronized"))
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "typealias G = java.util.concurrent.locks.ReentrantLock"))
        assertEquals(emptyList(), rules("SH3", "jvmTest/kotlin/p/T.kt" to "typealias S = kotlin.jvm.Synchronized"))
    }

    @Test
    fun `a typealias of another type is no hit`() {
        assertEquals(emptyList(), rules("SH1", main to "typealias V = my.Volatile"))
        assertEquals(emptyList(), rules("SH3", main to "typealias S = my.Synchronized"))
    }

    // ---- D: SH2 neighbours ----

    @Test
    fun `a line break ends a statement except inside parentheses opened after the equals sign`() {
        assertEquals(emptyList(), rules("SH2", fake to cell, use to "x.clock\n++y"))
        assertEquals(emptyList(), rules("SH2", fake to cell, use to "a.clock = a.clock\n + 1"))
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to cell, use to "a.clock = (a.clock\n + 1)"))
    }

    @Test
    fun `the report line is the prefix operator or the connector that selects the name`() {
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to cell, use to "++f\n .clock"))
        assertEquals(listOf("UseTest.kt:2"), rules("SH2", fake to cell, use to "f\n ?.clock += 1"))
        assertEquals(listOf("UseTest.kt:2"), rules("SH2", fake to cell, use to "run(\n f.clock++\n)"))
    }

    @Test
    fun `a guarded-by marker covers a chain from three lines above its first line and not from four`() {
        val marker = "// sync-hygiene-ignore: SH2 guarded-by lock"
        assertEquals(emptyList(), rules("SH2", fake to cell, use to "$marker\n\n\nother\n    .clock++"))
        assertEquals(listOf("UseTest.kt:6"), rules("SH2", fake to cell, use to "$marker\n\n\n\nother\n    .clock++"))
    }

    @Test
    fun `a nested declaration after a plain var does not lend it its getter`() {
        for (nested in listOf(
            "interface I { val v: Int get() = c.value }",
            "enum class E { A; val v: Int get() = c.value }",
            "companion object { val v: Int get() = c.value }",
            "init { val o = object { val v: Int get() = c.value } }",
            "fun g(): Int = 1\nval w: Int get() = c.value",
        )) {
            assertEquals(emptyList(), rules("SH2", fake to "var count = 0\n$nested\nfun f() { count++ }"), "nested: $nested")
        }
    }

    @Test
    fun `an annotated getter and a private setter still register the accessor form`() {
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to "var x: Long\n  @JvmName(\"g\") get() = c.value\n set(v) { c.value = v }", use to "f.x++"))
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to "var y: Long\n get() = c.value\n private set(v) { c.value = v }", use to "f.y++"))
    }

    @Test
    fun `a val extension is not an accessor cell and a destructuring var registers nothing`() {
        assertEquals(emptyList(), rules("SH2", fake to "val Fake.clockB: Int get() = c.value", use to "f.clockB++"))
        assertEquals(emptyList(), rules("SH2", fake to "var (a, b) = p\nget() = c.value", use to "f.a++\nf.b++"))
    }

    @Test
    fun `an unrelated import alias registers no stateCell`() {
        assertEquals(emptyList(), rules("SH2", fake to "import io.x.stateCellish as c\nvar clock by c(0)", use to "f.clock++"))
    }

    @Test
    fun `a backtick name with spaces is a cell name and a test name of another text is not`() {
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to "var `my clock` by stateCell(0)", use to "f.`my clock`++"))
        assertEquals(emptyList(), rules("SH2", fake to "var `my clock` by stateCell(0)", use to "fun `my clock++ works`() {}"))
    }

    @Test
    fun `the postfix form follows a very long chain`() {
        val chain: String = (1..6000).joinToString(".") { "a$it" }
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to cell, use to "$chain.clock++"))
    }

    @Test
    fun `two statements on one report line stay one hit and an ambiguous marker is reported`() {
        val problems: List<String> = SyncHygieneScanner.scanModule(
            listOf(fake to cell, use to "a.clock++; b.clock++ // sync-hygiene-ignore: SH2 not-a-cell Foo"),
        ).map { "${it.rule}@${it.line}" }
        assertEquals(listOf("SH-SUPPRESSION@1", "SH2@1"), problems)
    }

    // ---- E: no input crashes the scan (every loop on the token path is iterative) ----

    @Test
    fun `hostile inputs finish with a list`() {
        val inputs: List<String> = listOf(
            "(".repeat(20_000),
            "synchronized" + "<".repeat(20_000),
            "var x: Int\n" + "@a ".repeat(10_000) + "val y = 1\nget() = c.value",
            "var x: Int\n" + "private ".repeat(10_000) + "val y = 1\nget() = c.value",
            "\"\${".repeat(5_000),
            "a" + "?.a".repeat(8_000) + "?.clock++",
            "[".repeat(20_000) + "]".repeat(20_000) + ".clock++",
            "typealias A<" + "<".repeat(5_000) + "= Volatile",
        )
        for (text in inputs) {
            assertNotNull(SyncHygieneScanner.scanModule(listOf(fake to cell, main to text, use to text)), "input: ${text.take(40)}")
        }
    }
}
