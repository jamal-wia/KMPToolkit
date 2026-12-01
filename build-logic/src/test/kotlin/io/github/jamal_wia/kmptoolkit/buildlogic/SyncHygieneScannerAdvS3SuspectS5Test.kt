package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc: line breaks; Kotlin ends a `//` comment at a lone CR too (kotlinc verified), the tokenizer counts a lone CR as a line start but keeps the comment going, so code after it is blanked. */
class SyncHygieneScannerAdvS3SuspectS5Test {
    private val fake: String = "jvmMain/kotlin/p/Fake.kt"
    private val use: String = "jvmMain/kotlin/p/Use.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFile: String = "class Fake { var clock: Long by stateCell(0L)\n"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }

    private fun all(vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).map { "${it.file.substringAfterLast('/')}:${it.line}:${it.rule}" }

    @Test
    fun `code after a lone CR ends the line comment`() {
        assertEquals(listOf("Main.kt:2"), rules("SH1", main to "// c\r@Volatile var x = 0"))
        assertEquals(listOf("Main.kt:2"), rules("SH3", main to "// c\rval l = java.util.concurrent.locks.ReentrantLock()"))
        assertEquals(listOf("Fake.kt:3"), rules("SH2", fake to cellFile + " fun f() { } // c\r clock++\n}"))
    }

    @Test
    fun `control the same code after a line feed and after a CRLF`() {
        assertEquals(listOf("Main.kt:2"), rules("SH1", main to "// c\n@Volatile var x = 0"))
        assertEquals(listOf("Main.kt:2"), rules("SH1", main to "// c\r\n@Volatile var x = 0"))
    }
}
