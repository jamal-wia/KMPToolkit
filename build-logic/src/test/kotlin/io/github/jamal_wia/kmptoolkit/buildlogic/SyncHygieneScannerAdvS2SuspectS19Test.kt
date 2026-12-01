package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S19: a `not-a-cell` marker on or above the FIRST line of a statement broken before `.name++` does not cover it
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS19Test'`
 */
class SyncHygieneScannerAdvS2SuspectS19Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"
    private val marker: String = "// sync-hygiene-ignore: SH2 not-a-cell Foo"

    private fun problems(source: String): List<String> =
        SyncHygieneScanner.scanModule(listOf(fake to cell, use to source)).map { "${it.rule}@${it.file.substringAfterLast('/')}:${it.line}" }

    /**
     * CONTRIBUTING SH2 row: "a statement broken over lines is read as one" and the marker "covers only its own line or the next code
     * line"; KDoc of `scanModule`: a broken statement is "reported on its first line, covered by a marker on any line of the statement".
     * Here the statement starts on the line after the marker, but the hit is reported on the `.clock++` line (a single-line hit wins
     * over the merged one), so the marker covers no hit: the hit stays and the marker is reported stale. The same marker placed
     * between the two lines works, and so does a merged self-assignment (`other.clock =` / `other.clock + 1`).
     */
    @Test
    fun `marker above the first line of a chain broken before the property`() {
        assertEquals(emptyList(), problems("$marker\nother\n    .clock++"))
    }

    @Test
    fun `trailing marker on the first line of a chain broken before the property`() {
        assertEquals(emptyList(), problems("other $marker\n    .clock++"))
    }

    @Test
    fun `marker above a chain of three lines`() {
        assertEquals(emptyList(), problems("$marker\nother\n    .a\n    .clock++"))
    }

    /** Controls: the same chains with the marker between the lines, and the merged self-assignment, are covered today. */
    @Test
    fun `control marker between the lines and merged self assignment are covered`() {
        assertEquals(emptyList(), problems("other\n    $marker\n    .clock++"))
        assertEquals(emptyList(), problems("$marker\nother.clock =\n    other.clock + 1"))
        assertEquals(listOf("SH2@UseTest.kt:2"), problems("other\n    .clock++"))
    }
}
