package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc SH2: the self-assignment `(x as B).clock = (x as B).clock + 1` (parenthesised receiver); after an `if (c)` header on the same line the left receiver is read to start at the header's parenthesis, so the two sides never compare equal. */
class SyncHygieneScannerAdvS3SuspectS3Test {
    private val fake: String = "jvmMain/kotlin/p/Fake.kt"
    private val use: String = "jvmMain/kotlin/p/Use.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFile: String = "class Fake { var clock: Long by stateCell(0L)\n"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }

    private fun all(vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).map { "${it.file.substringAfterLast('/')}:${it.line}:${it.rule}" }

    @Test
    fun `parenthesised receiver self assignment after an if header is a hit`() {
        assertEquals(listOf("Use.kt:1"), rules("SH2", fake to cellFile + "}", use to "fun f(x: Any, c: Boolean) { if (c) (x as Fake).clock = (x as Fake).clock + 1 }"))
        assertEquals(listOf("Use.kt:1"), rules("SH2", fake to cellFile + "}", use to "fun f(x: Any, c: Boolean) { while (c) (x as Fake).clock = (x as Fake).clock - 1 }"))
    }

    @Test
    fun `control without a header and the compound form are hits`() {
        assertEquals(listOf("Use.kt:2"), rules("SH2", fake to cellFile + "}", use to "fun f(x: Any, c: Boolean) {\n (x as Fake).clock = (x as Fake).clock + 1 }"))
        assertEquals(listOf("Use.kt:1"), rules("SH2", fake to cellFile + "}", use to "fun f(x: Any, c: Boolean) { if (c) (x as Fake).clock++ }"))
    }
}
