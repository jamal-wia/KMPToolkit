package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc SH2: any receiver chain, `(a as B)` included; a `>` before the parenthesised receiver (a comparison) is taken for the end of a generic call's type arguments and the statement is dropped. */
class SyncHygieneScannerAdvS3SuspectS4Test {
    private val fake: String = "jvmMain/kotlin/p/Fake.kt"
    private val use: String = "jvmMain/kotlin/p/Use.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFile: String = "class Fake { var clock: Long by stateCell(0L)\n"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }

    private fun all(vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).map { "${it.file.substringAfterLast('/')}:${it.line}:${it.rule}" }

    @Test
    fun `parenthesised receiver after a greater-than comparison is a hit`() {
        assertEquals(listOf("Use.kt:1"), rules("SH2", fake to cellFile + "}", use to "fun f(x: Any, limit: Long): Boolean = limit > (x as Fake).clock++"))
        assertEquals(listOf("Use.kt:1"), rules("SH2", fake to cellFile + "}", use to "fun f(x: Any, limit: Long): Boolean = limit > (x as Fake).clock--"))
    }

    @Test
    fun `control a less-than comparison and a plain receiver are hits`() {
        assertEquals(listOf("Use.kt:1"), rules("SH2", fake to cellFile + "}", use to "fun f(x: Any, limit: Long): Boolean = limit < (x as Fake).clock++"))
        assertEquals(listOf("Use.kt:1"), rules("SH2", fake to cellFile + "}", use to "fun f(x: Fake, limit: Long): Boolean = limit > x.clock++"))
    }
}
