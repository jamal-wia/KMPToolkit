package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Unit S round 1: the breaker's own attacks (angles outside the unit's attack list). */
class SyncHygieneScannerAdvS1OwnTest {

    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun scan(vararg files: Pair<String, String>): List<SyncHygieneViolation> =
        SyncHygieneScanner.scanModule(files.toList())

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        scan(*files).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** Control for every "no hit" test above: the scanner does report a plain hit in this harness. */
    @Test
    fun `O-11 control`() {
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "f.clock++"))
        assertTrue(scan(main to "val l = ReentrantLock()").isNotEmpty())
    }

    /** A raw string whose content ends in quotes; code after it is still code. */
    @Test
    fun `O-17 raw string ending in quotes then code`() {
        val text = "val s = \"\"\"say \"hi\"\"\"\"; f.clock++\nval t = \"\"\"\"\"\"; f.clock++"
        assertEquals(listOf("$use:1", "$use:2"), rules("SH2", fake to cellFake, use to text))
    }

    /** Degenerate block comments: an empty one, and one whose first content character is a slash. */
    @Test
    fun `O-18 degenerate block comments`() {
        assertEquals(listOf("$use:1", "$use:3"), rules("SH2", fake to cellFake, use to "/**/ f.clock++\n/*/ f.clock++ */\n/**/f.clock++"))
    }

    /** Semaphore imported under an alias is still the JVM primitive. */
    @Test
    fun `O-19 semaphore alias`() {
        val text = "import java.util.concurrent.Semaphore as Sem\nval s = Sem(1)\nval t: Sem = s"
        assertEquals(listOf("$main:2", "$main:3"), rules("SH3", main to text))
    }

    /** Wildcard imports do not hide a primitive. */
    @Test
    fun `O-20 wildcard imports`() {
        val text = "import java.util.concurrent.atomic.*\nimport java.util.concurrent.locks.*\nval a = AtomicInteger()\nval l = ReentrantLock()"
        assertEquals(listOf("$main:3", "$main:4"), rules("SH3", main to text))
    }

    /** Two cells on one line report once per line (documented per-line dedupe) but still report. */
    @Test
    fun `O-21 two cells on one line`() {
        val decl = "class F {\n var a: Int by stateCell(0)\n var b: Int by stateCell(0)\n}"
        assertEquals(listOf("$use:1"), rules("SH2", fake to decl, use to "f.a++; f.b++"))
    }

    /** CRLF files: a marker and the hits behave as with LF line endings. */
    @Test
    fun `O-16 crlf line endings`() {
        val marked = "// low-level-sync: hot-path - measured\r\nval l = ReentrantLock()\r\n"
        assertEquals(emptyList(), rules("SH3", main to marked))
        assertEquals(listOf("$main:1"), rules("SH3", main to "val l = ReentrantLock()\r\n"))
        val crlfUse = "f.clock++\r\n// c\r\nf.clock += 1\r\n"
        assertEquals(listOf("$use:1", "$use:3"), rules("SH2", fake to cellFake, use to crlfUse))
    }
}
