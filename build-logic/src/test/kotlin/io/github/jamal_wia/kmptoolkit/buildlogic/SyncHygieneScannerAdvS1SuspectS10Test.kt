package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 1 SUSPECT S10: identifiers with non-ASCII letters: a volatile name is registered truncated and an unrelated identifier is flagged
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS1SuspectS10Test'`
 */
class SyncHygieneScannerAdvS1SuspectS10Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** SH2 on a name declared @Volatile: the whole identifier (Kotlin allows Unicode letters) is the name. */
    @Test
    fun `non ascii volatile name is registered whole`() {
        val decl: String = "@Volatile var na\u00efve = 0 // low-level-sync: hot-path - ok"
        assertEquals(listOf("$use:1"), rules("SH2", fake to decl, use to "f.na\u00efve++"))
    }

    @Test
    fun `non ascii prefixed identifier is not the cell`() {
        val decl: String = "@Volatile var clock = 0 // low-level-sync: hot-path - ok"
        assertEquals(emptyList(), rules("SH2", fake to "$decl\nvar \u00e9clock = 0\nfun g() { \u00e9clock++ }"))
    }
}
