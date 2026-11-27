package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc scanModule: a `not-a-cell` marker "covers a line that holds exactly one candidate statement (counting every statement whose span holds that line)". Statements sharing a report line are counted on every line of their joint span. */
class SyncHygieneScannerAdvS7SuspectS10Test {
    private val main = "commonMain/kotlin/p/F.kt"

    private fun hits(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan(main, text).filter { it.rule == rule }.map { it.line }

    /** KDoc scanModule ambiguity. */
    @Test
    fun `a line held by one statement is not ambiguous because another shares its report line`() {
        assertEquals(emptyList(), hits("SH-SUPPRESSION", """fun f(x: Bar, y: Bar) {
x.self() // sync-hygiene-ignore: SH2 not-a-cell Other
    .value++; y.value++
}
"""))
    }

    /** control */
    @Test
    fun `control the shared line itself is ambiguous`() {
        assertEquals(listOf(3), hits("SH-SUPPRESSION", """fun f(x: Bar, y: Bar) {
x.self()
    .value++; y.value++ // sync-hygiene-ignore: SH2 not-a-cell Other
}
"""))
    }

}
