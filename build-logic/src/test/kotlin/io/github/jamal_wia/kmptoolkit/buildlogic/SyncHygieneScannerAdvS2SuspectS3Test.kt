package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S3: a backtick-quoted annotation name (@`Volatile`, @`Synchronized`) hides SH1/SH3 now that plain-identifier backticks are code
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS3Test'`
 */
class SyncHygieneScannerAdvS2SuspectS3Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    /** CONTRIBUTING SH1: "the annotation `@Volatile` (also `@kotlin.concurrent.Volatile` ...)"; a backticked identifier is the same annotation. The lexer keeps the name but blanks the two backticks to spaces, leaving `@ Volatile`. */
    @Test
    fun `backticked Volatile annotation is SH1`() {
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "@`Volatile` var x = 0"))
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "@kotlin.concurrent.`Volatile` var x = 0"))
    }

    @Test
    fun `backticked Synchronized annotation is SH3`() {
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "@`Synchronized` fun f() {}".replace("{}", "{}")))
    }
}
