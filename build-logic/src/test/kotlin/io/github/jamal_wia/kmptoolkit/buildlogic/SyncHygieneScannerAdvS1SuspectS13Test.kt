package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 1 SUSPECT S13: a named argument, a local shadow or a copy(count = count + 1) in the declaring file is flagged as a self-assignment RMW
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS1SuspectS13Test'`
 */
class SyncHygieneScannerAdvS1SuspectS13Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** SH2 "x = x <op> ..." is an assignment; a named argument `count = count + 1` assigns nothing. */
    @Test
    fun `named argument is not an assignment`() {
        val decl: String = "class A {\n    var count: Int by stateCell(0)\n    fun g(s: S) = s.copy(count = count + 1)\n}"
        assertEquals(emptyList(), rules("SH2", fake to decl))
        val ctl: String = "class A {\n    var count: Int by stateCell(0)\n    fun g() { count = count + 1 }\n}"
        assertEquals(listOf("$fake:3"), rules("SH2", fake to ctl)) // control: a real self assignment is a hit
    }

    @Test
    fun `local val shadow is not an assignment`() {
        val decl: String = "class A {\n    var count: Int by stateCell(0)\n    fun g() { val count = count + 1 }\n}"
        assertEquals(emptyList(), rules("SH2", fake to decl))
    }
}
