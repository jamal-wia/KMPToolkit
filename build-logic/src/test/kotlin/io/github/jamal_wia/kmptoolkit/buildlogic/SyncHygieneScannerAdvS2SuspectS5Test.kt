package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S5: the bracketed annotation form of @Synchronized (`@[Synchronized]`, `@get:[Synchronized ...]`) is missed by SH3 though the bracketed Volatile is handled
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS5Test'`
 */
class SyncHygieneScannerAdvS2SuspectS5Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    /** KDoc SH1 lists the bracketed form `@[JvmField Volatile]`; SH3 says "`@Synchronized` (qualified and use-site forms)" and the bracketed form is the same use-site syntax. */
    @Test
    fun `bracketed Synchronized is SH3`() {
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "@[Synchronized] fun f() {}"))
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "@get:[Synchronized JvmName(\"x\")] val a get() = 1"))
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "@[JvmName(\"x\") Synchronized] fun g() {}"))
    }
}
