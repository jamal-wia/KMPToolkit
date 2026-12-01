package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 6 (contract-lawyer, marker placed so it covers the wrong statement), a `not-a-cell` marker on a line inside a multi-line
 * statement silences the OUTER statement as well as the inner one it was written for.
 * Contract: KDoc "A `not-a-cell` marker names ONE foreign type, so it covers a line that holds exactly one candidate statement;
 * on a line with several the statements stay hits and the marker is reported as ambiguous", CONTRIBUTING "covers only its own line
 * or the next code line". The scan matches a marker to a statement by "the marker's line lies in the statement's line span", and
 * the span of a receiver chain runs from the first token of its receiver to its operator; the lambda argument of an earlier call of
 * the chain lies inside that span. The line of the lambda therefore holds TWO candidate statements (the inner `it.c++` and the
 * outer `.c++` whose receiver contains it), yet the outer one is silenced without a word. Every input is legal on kotlinc 2.4.21
 * (kt/s3.kt).
 */
class SyncHygieneScannerAdvS6SuspectS3Test {
    private val foo = "commonMain/kotlin/p/Foo.kt" to "class Foo { @Volatile var c = 0 }\n"

    private fun user(markerOnLine3: String, markerOnLine4: String): Pair<String, String> =
        "commonMain/kotlin/p/B.kt" to
            "fun f(items: List<Foo>) {\n    items\n        .first { it.c++ > 0 }$markerOnLine3\n        .c++$markerOnLine4\n}\n"

    private fun sh2(vararg files: Pair<String, String>): List<Int> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == "SH2" && it.file.endsWith("B.kt") }.map { it.line }

    @Test
    fun `control without a marker both statements are hits`() {
        assertEquals(listOf(3, 4), sh2(foo, user("", "")))
    }

    @Test
    fun `control a marker on the line of the outer operator covers the outer statement only`() {
        assertEquals(listOf(3), sh2(foo, user("", " // sync-hygiene-ignore: SH2 not-a-cell Bar")))
    }

    @Test
    fun `a marker on the line of the inner statement does not silence the outer one`() {
        val outerStillReported: Boolean = 4 in sh2(foo, user(" // sync-hygiene-ignore: SH2 not-a-cell Bar", ""))
        assertEquals(true, outerStillReported, "the outer .c++ on line 4 must stay a hit (or the marker be reported as ambiguous)")
    }
}
