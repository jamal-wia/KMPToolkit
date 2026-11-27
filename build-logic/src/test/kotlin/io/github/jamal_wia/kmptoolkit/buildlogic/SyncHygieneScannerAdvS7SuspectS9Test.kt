package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc: a `not-a-cell` marker "covers ONLY its own line (a trailing marker) or the next code line, and a marker that covers no hit is itself a violation (stale)". A line holding only a string or character literal is not counted as code, so the marker slides to the next line. */
class SyncHygieneScannerAdvS7SuspectS9Test {
    private val main = "commonMain/kotlin/p/F.kt"

    private fun hits(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan(main, text).filter { it.rule == rule }.map { it.line }

    /** KDoc marker reach. */
    @Test
    fun `a trailing marker on a literal line does not cover the next statement`() {
        assertEquals(listOf("SH-SUPPRESSION", "SH2"), SyncHygieneScanner.scan(main, """fun f(o: Flow) {
val name =
    "worker" // sync-hygiene-ignore: SH2 not-a-cell Other
o.value++
}
""").map { it.rule }.sorted(), "string line")
        assertEquals(listOf("SH-SUPPRESSION", "SH2"), SyncHygieneScanner.scan(main, """fun f(o: Flow) {
val sql = ${"\"\"\""}
    select
    ${"\"\"\""} // sync-hygiene-ignore: SH2 not-a-cell Other
o.value++
}
""").map { it.rule }.sorted(), "raw string end")
        assertEquals(listOf("SH-SUPPRESSION", "SH2"), SyncHygieneScanner.scan(main, """fun f(o: Flow) {
val k =
    'a' // sync-hygiene-ignore: SH2 not-a-cell Other
o.value++
}
""").map { it.rule }.sorted(), "character line")
    }

    /** KDoc marker reach: the next code line. */
    @Test
    fun `a marker above a literal line covers that line only`() {
        assertEquals(listOf("SH-SUPPRESSION", "SH2"), SyncHygieneScanner.scan(main, """fun f(o: Flow) {
val name =
// sync-hygiene-ignore: SH2 not-a-cell Other
    "worker"
o.value++
}
""").map { it.rule }.sorted(), "string line")
    }

    /** control */
    @Test
    fun `control a trailing marker on another code line is stale and covers nothing below`() {
        assertEquals(listOf("SH-SUPPRESSION", "SH2"), SyncHygieneScanner.scan(main, """fun f(o: Flow) {
val name =
    1 // sync-hygiene-ignore: SH2 not-a-cell Other
o.value++
}
""").map { it.rule }.sorted(), "number line")
    }

}
