package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 4 fixer: the invariants behind the six suspects, beyond the single inputs the breaker named. A parenthesised
 * assignment target is read through its parentheses but never confuses a call or a header with a target, an explicit
 * import beats a star import, identifiers are classified by code point, and a long chain of registered names is still a hit.
 */
class SyncHygieneScannerAdvS4FixTest {
    private val decl: String = "class F { @Volatile var count = 0\n"

    private fun sh2(body: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", decl + body + "\n}\n").filter { it.rule == "SH2" }.map { it.line }

    private fun sh3(text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/Main.kt", text).filter { it.rule == "SH3" }.map { it.line }

    @Test
    fun `nested parentheses and the other compound operators are read through`() {
        assertEquals(listOf(2), sh2("  fun f() { ((count))++ }"))
        assertEquals(listOf(2), sh2("  fun f() { (count) *= 2 }"))
        assertEquals(listOf(2), sh2("  fun f(a: F) { (a.count)-- }"))
        assertEquals(listOf(2), sh2("  fun f(a: F) { (a?.count) -= 1 }"))
    }

    @Test
    fun `a call argument list or a header around the name is not an assignment target`() {
        assertEquals(emptyList(), sh2("  fun f(y: Int) { var z = 0\n if (count) ++z\n while (count) --z\n when (count) ++z }"), "headers")
        assertEquals(emptyList(), sh2("  fun f() { g(count)\n ++h }"), "a call, then a statement on the next line")
        assertEquals(emptyList(), sh2("  fun f() { val x = (count)\n ++h }"), "a parenthesised read")
    }

    @Test
    fun `a parenthesised target of a prefix operator`() {
        assertEquals(listOf(2), sh2("  fun f() { ++(count) }"))
    }

    @Test
    fun `a parenthesised target that is marked is covered`() {
        assertEquals(emptyList(), sh2("  fun f() { (count)++ } // sync-hygiene-ignore: SH2 guarded-by lock"))
    }

    @Test
    fun `an explicit import wins over a star import in both directions`() {
        val jvm: String = "import java.util.concurrent.Semaphore\n"
        val kx: String = "import kotlinx.coroutines.sync.Semaphore\n"
        val body: String = "val s = Semaphore(1)\n"
        assertEquals(listOf(4), sh3(jvm + "import kotlinx.coroutines.sync.*\n\n" + body))
        assertEquals(emptyList(), sh3(kx + "import java.util.concurrent.*\n\n" + body), "explicit kotlinx over a JVM star")
        assertEquals(emptyList(), sh3(jvm + kx + body), "two explicit imports clash: stay silent")
        assertEquals(emptyList(), sh3("import java.util.concurrent.*\nimport kotlinx.coroutines.sync.*\n\n" + body), "two stars clash")
    }

    @Test
    fun `an alias of an alias of Volatile is counted at the typealias and also in its chain`() {
        val rules: List<String> = SyncHygieneScanner
            .scan("commonMain/kotlin/p/F.kt", "import kotlin.concurrent.Volatile as Vol\n@Vol var a = 0\ntypealias V = Vol\n")
            .map { "${it.line}:${it.rule}" }
        assertEquals(listOf("2:SH1", "3:SH1"), rules)
    }

    @Test
    fun `a supplementary plane letter is part of a name`() {
        val astral: String = "𝑥"
        assertEquals(emptyList(), sh3("val ${astral}ReentrantLock = 1\n"), "a name that merely ends in a primitive's name")
        assertEquals(listOf(1), sh3("val ${astral} = ReentrantLock()\n"), "a use next to an astral name")
        assertEquals(listOf(2), SyncHygieneScanner.scan(
            "commonMain/kotlin/p/F.kt", "class A { @Volatile var count = 0\n fun f() { this@A.count++; $astral@ run { count++ } } }\n",
        ).filter { it.rule == "SH2" }.map { it.line }.distinct())
    }

    @Test
    fun `a chain longer than the bound is still a hit in the postfix form and is not read for its receiver`() {
        val chain: String = "clock.".repeat(300)
        val files: List<Pair<String, String>> = listOf(
            "commonMain/kotlin/p/F.kt" to "class F { @Volatile var clock = 0 }\n",
            "commonMain/kotlin/p/U.kt" to "fun g(a: Any) {\n a.${chain}clock++\n ++a.${chain}clock\n a.${chain}clock = a.${chain}clock + 1\n}\n",
        )
        val lines: List<Int> = SyncHygieneScanner.scanModule(files).filter { it.rule == "SH2" && it.file.endsWith("U.kt") }.map { it.line }
        assertEquals(listOf(2), lines, "only the postfix form is read at any depth (the stated limit for the others)")
    }
}
