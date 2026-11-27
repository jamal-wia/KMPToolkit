package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** Regex cost / bounded scan (RULES attack 6, UNIT attack 6): the scan of one long line must stay near-linear; the back search of `by stateCell(`, the forward search of `@Volatile` and the end-of-line search of a backtick name each walk the rest or the start of the LINE per token, so a long line costs quadratic time (measured: 25000 `by stateCell(0) ` = 4.5 s, 50000 = 17.5 s). */
class SyncHygieneScannerAdvS3SuspectS8Test {
    private val fake: String = "jvmMain/kotlin/p/Fake.kt"
    private val use: String = "jvmMain/kotlin/p/Use.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFile: String = "class Fake { var clock: Long by stateCell(0L)\n"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }

    private fun all(vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).map { "${it.file.substringAfterLast('/')}:${it.line}:${it.rule}" }

    private fun millis(text: String): Long {
        val t0: Long = System.nanoTime()
        SyncHygieneScanner.scanModule(listOf(main to text))
        return (System.nanoTime() - t0) / 1_000_000
    }

    /** Quadratic cost shows as a ratio near 16 for 4x the input, linear near 4; the bound is 9 and applies only above 1.5 s. */
    private fun assertNearLinear(unit: String, small: Int) {
        millis(unit.repeat(2000)) // warm up
        val a: Long = maxOf(1, millis(unit.repeat(small)))
        val b: Long = millis(unit.repeat(small * 4))
        println("PERF unit=[$unit] small=$small ms=$a big ms=$b")
        assert(b < 1500 || b < a * 9) { "unit [$unit]: ${small} reps took $a ms, ${small * 4} reps took $b ms (ratio ${b.toDouble() / a})" }
    }

    @Test
    fun `a long line of delegates is scanned in near linear time`() = assertNearLinear("by stateCell(0) ", 6_000)

    @Test
    fun `a long line of volatile annotations is scanned in near linear time`() = assertNearLinear("@Volatile ", 12_500)

    @Test
    fun `a long line of backtick names is scanned in near linear time`() = assertNearLinear("`a` ", 50_000)

    @Test
    fun `control a long line of plain declarations is near linear`() = assertNearLinear("var x = 0; ", 12_500)
}
