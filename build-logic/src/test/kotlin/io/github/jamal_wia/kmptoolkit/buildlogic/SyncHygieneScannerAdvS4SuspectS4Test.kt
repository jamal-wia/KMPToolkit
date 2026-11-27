package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 4 (contract-lawyer), SH1 spellings. KDoc: "an import alias of it (`import kotlin.concurrent.Volatile as Vol` counts every
 * `@Vol`), and a `typealias` of it, counted once at the `typealias`". A `typealias` whose target is the import alias
 * (`typealias V = Vol`) is a typealias of `Volatile`, yet nothing is counted: the typealias guard compares the target text
 * with `Volatile` / `kotlin.*.Volatile` only and never with the import aliases. The SH3 sibling is counted (its alias set is
 * consulted for every identifier), so the two rules disagree, and `@V var x` then hides a `@Volatile` field completely.
 */
class SyncHygieneScannerAdvS4SuspectS4Test {
    private fun rules(text: String): List<String> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).map { "${it.line}:${it.rule}" }

    @Test
    fun `control a typealias of the qualified name is counted`() {
        assertEquals(listOf("1:SH1"), rules("typealias V = kotlin.concurrent.Volatile\n"), "control")
    }

    @Test
    fun `control the sibling rule counts a typealias of an import alias`() {
        assertEquals(listOf("2:SH3"), rules("import kotlin.jvm.Synchronized as Sy\ntypealias S = Sy\n"), "control")
    }

    @Test
    fun `a typealias of an import alias of Volatile is counted at the typealias`() {
        assertEquals(listOf("2:SH1"), rules("import kotlin.concurrent.Volatile as Vol\ntypealias V = Vol\n"))
    }
}
