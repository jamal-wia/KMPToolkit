package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit S round 1: whole-module behaviour of `scanModule` and the ratchet (KDoc: two passes, one registry from all files;
 * ratchet: "one problem per difference", the baseline can only shrink).
 */
class SyncHygieneScannerAdvS1ModuleTest {

    private val files: List<Pair<String, String>> = listOf(
        "jvmTest/kotlin/p/FakeA.kt" to "class FakeA { var clock: Long by stateCell(0L) }",
        "commonTest/kotlin/p/FakeB.kt" to "class FakeB { @Volatile var tick: Int = 0 // low-level-sync: hot-path - r\n}",
        "commonTest/kotlin/p/U1Test.kt" to "fun a() { fa.clock++ ; fb.tick += 1 }",
        "commonMain/kotlin/p/Prod.kt" to "val l = ReentrantLock()\nfun b() { x.clock-- }",
        "iosTest/kotlin/p/Odd.kt" to "// sync-hygiene-ignore: SH2 not-a-cell Z\nval q = 1",
    )

    /** "Pass 1 builds one registry from all files": the result must not depend on the order of the files. */
    @Test
    fun `result is independent of file order`() {
        val seed = 4242L
        val expected: List<SyncHygieneViolation> = SyncHygieneScanner.scanModule(files)
        assertTrue(expected.size >= 4, "control: the fixture must produce hits, got $expected")
        val rnd = java.util.Random(seed)
        repeat(20) { round ->
            val shuffled = files.shuffled(rnd)
            assertEquals(expected, SyncHygieneScanner.scanModule(shuffled), "round $round seed $seed order ${shuffled.map { it.first }}")
        }
    }

    /** One name declared in two files: both declaring files get the bare form, a third file only the qualified form. */
    @Test
    fun `name declared in two files`() {
        val decl = "class F { var clock: Long by stateCell(0L) }"
        val v = SyncHygieneScanner.scanModule(
            listOf(
                "jvmTest/kotlin/A.kt" to "$decl\nfun a() { clock++ }",
                "jvmTest/kotlin/B.kt" to "$decl\nfun b() { clock++ }",
                "jvmTest/kotlin/C.kt" to "fun c() { clock++\n f.clock++ }",
            ),
        ).filter { it.rule == "SH2" }.map { "${it.file.substringAfterLast('/')}:${it.line}" }
        assertEquals(listOf("A.kt:2", "B.kt:2", "C.kt:2"), v)
    }

    /** "Modules are isolated": a registry never leaks between two scanModule calls (control: same text hits in-module). */
    @Test
    fun `registry does not leak between calls`() {
        val use = "commonTest/kotlin/U.kt" to "f.clock++"
        assertEquals(emptyList(), SyncHygieneScanner.scanModule(listOf(use)))
        assertEquals(1, SyncHygieneScanner.scanModule(listOf("jvmTest/kotlin/F.kt" to "var clock: Long by stateCell(0L)", use)).size)
        assertEquals(emptyList(), SyncHygieneScanner.scanModule(listOf(use)))
    }

    /** Ratchet: "a count ABOVE the baseline is a new hit ... BELOW means improved"; a prefix-sharing module is not mine. */
    @Test
    fun `ratchet reports each difference once and ignores foreign prefixes`() {
        val counts: Map<String, Int> = mapOf("m/src/a/kotlin/X.kt:SH3" to 2, "m/src/a/kotlin/Y.kt:SH1" to 1)
        val baseline: Map<String, Int> = mapOf(
            "m/src/a/kotlin/X.kt:SH3" to 1,
            "m/src/a/kotlin/Y.kt:SH1" to 1,
            "m/src/a/kotlin/Gone.kt:SH3" to 3,
            "m2/src/a/kotlin/X.kt:SH3" to 9,
            "m/sub/src/a/kotlin/X.kt:SH3" to 9,
        )
        val problems: List<String> = SyncHygieneScanner.ratchet("m", counts, baseline, emptyList())
        assertEquals(2, problems.size, problems.toString())
        assertTrue(problems.any { "X.kt:SH3: 2 hit(s), baseline allows 1" in it }, problems.toString())
        assertTrue(problems.any { "Gone.kt:SH3: 0 hit(s)" in it && "remove its baseline line" in it }, problems.toString())
        assertEquals(emptyList(), SyncHygieneScanner.ratchet("m", counts, counts, emptyList()))
    }
}
