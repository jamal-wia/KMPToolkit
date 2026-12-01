package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S7: code after an import or package header on the same line is blanked with the whole line
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS7Test'`
 */
class SyncHygieneScannerAdvS2SuspectS7Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    /** KDoc: "`import` and `package` lines are skipped"; Kotlin allows `;` after a header followed by a declaration on the same line, so only the header is skippable. */
    @Test
    fun `volatile after an import on the same line`() {
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "import a.B; @Volatile var x = 0"))
    }

    @Test
    fun `volatile after the package header on the same line`() {
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "package p; @Volatile var x = 0"))
    }

    @Test
    fun `a backtick keyword named import cell statement at line start is not a header`() {
        val declaring = "class A { @Volatile var `import`: Int = 0\n fun f() {\n `import`++\n } }"
        assertEquals(listOf("Fake.kt:3"), rules("SH2", fake to declaring))
    }
}
