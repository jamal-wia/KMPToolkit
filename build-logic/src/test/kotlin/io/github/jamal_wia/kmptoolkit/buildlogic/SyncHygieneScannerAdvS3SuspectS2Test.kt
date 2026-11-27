package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc SH2: `++x` and `--x` in a declaring file or through a receiver. A prefix operator right after the `)` of an if/while/for header (or after `return@label`) is read as a postfix of the parenthesis. */
class SyncHygieneScannerAdvS3SuspectS2Test {
    private val fake: String = "jvmMain/kotlin/p/Fake.kt"
    private val use: String = "jvmMain/kotlin/p/Use.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFile: String = "class Fake { var clock: Long by stateCell(0L)\n"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }

    private fun all(vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).map { "${it.file.substringAfterLast('/')}:${it.line}:${it.rule}" }

    @Test
    fun `prefix increment after a statement header is a hit`() {
        val src = cellFile + " fun a(c: Boolean) { if (c) ++clock }\n fun b(c: Boolean) { while (c) --clock }\n fun d() { for (i in 0..2) ++clock }\n fun e(c: Boolean) { if (c) {} else if (c) --clock }\n}"
        assertEquals(listOf("Fake.kt:2", "Fake.kt:3", "Fake.kt:4", "Fake.kt:5"), rules("SH2", fake to src))
    }

    @Test
    fun `prefix increment through a receiver after an if header is a hit`() {
        assertEquals(listOf("Use.kt:1"), rules("SH2", fake to cellFile + "}", use to "fun f(fk: Fake, c: Boolean) { if (c) ++fk.clock }"))
    }

    @Test
    fun `prefix increment after a return label is a hit`() {
        assertEquals(listOf("Fake.kt:2"), rules("SH2", fake to cellFile + " fun a() { run { return@run ++clock } }\n}"))
    }

    @Test
    fun `control the postfix and the line broken forms are hits`() {
        assertEquals(listOf("Fake.kt:2", "Fake.kt:5"), rules("SH2", fake to cellFile + " fun a(c: Boolean) { if (c) clock++ }\n fun b(c: Boolean) {\n if (c)\n ++clock }\n}"))
    }
}
