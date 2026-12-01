package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S11: the `not-a-cell <Type>` marker rejects a package-qualified or non-ASCII type name as malformed
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS11Test'`
 */
class SyncHygieneScannerAdvS2SuspectS11Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    /** CONTRIBUTING SH2: "`// sync-hygiene-ignore: SH2 not-a-cell <Type>` (a type name ...)"; the type regex is `[A-Z][\w.]*` so a qualified type that starts with a package or a Unicode type name is rejected. */
    @Test
    fun `package qualified type name is a type name`() {
        assertEquals(emptyList(), SyncHygieneScanner.scanModule(listOf(fake to cell, use to "// sync-hygiene-ignore: SH2 not-a-cell p.Foo\na.clock++")).map { it.toString() })
    }

    @Test
    fun `non ASCII type name is a type name`() {
        assertEquals(emptyList(), SyncHygieneScanner.scanModule(listOf(fake to cell, use to "// sync-hygiene-ignore: SH2 not-a-cell \u0422\u0438\u043f\na.clock++")).map { it.toString() })
    }
}
