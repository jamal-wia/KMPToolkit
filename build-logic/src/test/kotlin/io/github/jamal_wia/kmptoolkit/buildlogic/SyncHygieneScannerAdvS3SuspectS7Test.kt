package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc: a lexer must not hide code; a hex literal ending in E or e followed by + or - (`0xE+x`, legal Kotlin: hex has no exponent) is swallowed with the following identifier into one NUMBER token (compared with kotlinc's own lexer). */
class SyncHygieneScannerAdvS3SuspectS7Test {
    private val fake: String = "jvmMain/kotlin/p/Fake.kt"
    private val use: String = "jvmMain/kotlin/p/Use.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFile: String = "class Fake { var clock: Long by stateCell(0L)\n"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }

    private fun all(vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).map { "${it.file.substringAfterLast('/')}:${it.line}:${it.rule}" }

    @Test
    fun `an operand after a hex literal ending in E is seen`() {
        assertEquals(listOf("Fake.kt:2"), rules("SH2", fake to cellFile + " fun f(): Long { return 0xE+clock++ }\n}"))
        assertEquals(listOf("Fake.kt:2"), rules("SH2", fake to cellFile + " fun f(): Long { return 0x1E-clock-- }\n}"))
        assertEquals(listOf("Use.kt:1"), rules("SH2", fake to cellFile + "}", use to "fun f(a: Fake) = 0xFFE-a.clock++"))
    }

    @Test
    fun `control with spaces and a decimal exponent`() {
        assertEquals(listOf("Fake.kt:2"), rules("SH2", fake to cellFile + " fun f(): Long { return 0xE + clock++ }\n}"))
    }
}
