package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S18: a line with thousands of modifiers or annotations after a `var` line overflows the stack (the unbounded group loop of `startsDeclaration`)
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS18Test'`
 */
class SyncHygieneScannerAdvS2SuspectS18Test {
    private val main: String = "commonMain/kotlin/p/Main.kt"

    /**
     * Round 1 S1 repaired the same defect class for receiver chains ("the group loop of a regex recurses per iteration, so any unbounded
     * repetition is a crash"); `startsDeclaration` (read for the three lines after every `var` line, accessor form) still has one.
     * A scan of any text must end with a list of violations, never a StackOverflowError that fails the build task.
     */
    @Test
    fun `thousands of modifiers on the line after a var do not crash the scan`() {
        val source = "var x: Int\n" + "private ".repeat(5000) + "val y = 1\nget() = c.value"
        assertEquals(emptyList(), SyncHygieneScanner.scanModule(listOf(main to source)).map { it.toString() })
    }

    @Test
    fun `thousands of annotations on the line after a var do not crash the scan`() {
        val source = "var x: Int\n" + "@a ".repeat(5000) + "val y = 1\nget() = c.value"
        assertEquals(emptyList(), SyncHygieneScanner.scanModule(listOf(main to source)).map { it.toString() })
    }
}
