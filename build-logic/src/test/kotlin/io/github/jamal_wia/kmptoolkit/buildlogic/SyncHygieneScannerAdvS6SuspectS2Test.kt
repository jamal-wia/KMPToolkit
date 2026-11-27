package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 6 (contract-lawyer), a suppression marker is read from the middle of an ordinary line comment.
 * Contract: KDoc "Suppression markers are read only from real `//` line comments: a marker or a documentation of the format
 * inside a string, a raw string, a block comment or KDoc is neither" and CONTRIBUTING ("a comment on the same line or within the
 * three lines above"). The marker regexes (`//\s*low-level-sync:` and `//\s*sync-hygiene-ignore:`) are not anchored to the start of
 * the comment, so the SECOND `//` inside a line comment is read as a marker:
 *  - a comment that quotes a valid marker ("Each primitive needs '// low-level-sync: hot-path - measured' above it.") silences the
 *    primitive below it;
 *  - a marker that somebody commented out with a second `//` ("// // low-level-sync: hot-path - old reason") still silences it;
 *  - a comment that quotes the format with its placeholders ("// Mark it with '// low-level-sync: <category> - <reason>'") fails the
 *    build as a malformed suppression.
 * The lexer (comments projection) already separates real line comments from the rest; the marker must be the comment itself. Every
 * input is legal on kotlinc 2.4.21 (kt/s2.kt).
 */
class SyncHygieneScannerAdvS6SuspectS2Test {
    private fun scan(text: String): List<Pair<Int, String>> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).map { it.line to it.rule }

    @Test
    fun `control a marker that is the whole comment suppresses and a trailing one too`() {
        assertEquals(emptyList(), scan("// low-level-sync: hot-path - measured\nval a = synchronized(Any()) { 1 }\n"))
        assertEquals(emptyList(), scan("val a = synchronized(Any()) { 1 } // low-level-sync: hot-path - measured\n"))
        assertEquals(listOf(2 to "SH3"), scan("// Each primitive needs a marker above it.\nval a = synchronized(Any()) { 1 }\n"), "prose alone suppresses nothing")
    }

    @Test
    fun `a comment that quotes a valid marker does not suppress the primitive below it`() {
        val text = "// Each primitive needs '// low-level-sync: hot-path - measured' above it.\nval a = synchronized(Any()) { 1 }\n"
        assertEquals(listOf(2 to "SH3"), scan(text))
    }

    @Test
    fun `a marker commented out with a second slash pair does not suppress`() {
        val text = "// // low-level-sync: hot-path - old reason\nval a = synchronized(Any()) { 1 }\n"
        assertEquals(listOf(2 to "SH3"), scan(text))
        val ignore = "class A { @Volatile var c = 0\n// // sync-hygiene-ignore: SH2 guarded-by lock\nfun f() { c++ } }\n"
        assertEquals(listOf(3 to "SH2"), scan(ignore).filter { it.second == "SH2" })
    }

    @Test
    fun `a comment that quotes the marker format is not a malformed marker`() {
        assertEquals(emptyList(), scan("// Mark it with '// low-level-sync: <category> - <reason>' when it must stay.\nval a = 1\n"))
        assertEquals(emptyList(), scan("// Use '// sync-hygiene-ignore: SH2 not-a-cell <Type>' for a same-named property.\nval a = 1\n"))
        // control: a real malformed marker is still reported
        assertEquals(listOf(1 to "SH-SUPPRESSION"), scan("// low-level-sync: bogus - reason\nval a = 1\n"))
    }
}
