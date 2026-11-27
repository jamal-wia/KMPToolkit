package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 1 SUSPECT S12: a multi-dollar string ($$"""...) with a literal ${ makes the lexer treat the rest of the file as string (missed RMW) and literal ${expr} text as code (false hit)
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS1SuspectS12Test'`
 */
class SyncHygieneScannerAdvS1SuspectS12Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** Kotlin 2.4 multi-dollar interpolation: in `$$"""` text `${` is a literal and only `$${` starts a template. */
    @Test
    fun `literal dollar brace in a multi dollar string does not hide following code`() {
        val text: String = "val t = \$\$\"\"\"price: \${\"\"\"\nfake.clock++\nval u = \"\"\"x\"\"\""
        assertEquals(listOf("$use:2"), rules("SH2", fake to cellFake, use to text))
    }

    @Test
    fun `literal dollar brace expression in a multi dollar string is not code`() {
        val text: String = "val t = \$\$\"\"\"literal \${fake.clock++} text\"\"\""
        assertEquals(emptyList(), rules("SH2", fake to cellFake, use to text))
    }
}
