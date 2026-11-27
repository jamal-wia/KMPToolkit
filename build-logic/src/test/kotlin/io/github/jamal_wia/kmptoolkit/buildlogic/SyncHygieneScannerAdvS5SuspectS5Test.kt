package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 5 (lexer-adversary), SH1, SH2, SH3 and the markers, a shebang line.
 * KDoc of SyncHygieneScanner: comments are never code and "Suppression markers are read only from real `//` line comments".
 * Kotlin lexes a first line that starts with `#!` (also behind a byte order mark) as a comment up to the line end, in a `.kt` file too
 * (kotlinc 2.4.21 compiles `#!/usr/bin/env /*` + `class A { @Volatile var count = 0 }` + `// */` to a class with a volatile field, and the same
 * with a `"` or a raw-string opener on that line). The tokenizer has no such comment: it starts a block comment, a string or a raw
 * string on the shebang line and blanks the real code that follows (or reads a `//` inside the shebang as a marker comment).
 */
class SyncHygieneScannerAdvS5SuspectS5Test {
    private fun lines(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == rule }.map { it.line }

    private val cell: String = "class A {\n    @Volatile var count = 0\n    fun f() { count++ }\n}\n"

    @Test
    fun `control a shebang line without an opener changes nothing`() {
        assertEquals(listOf(4), lines("SH2", "#!/usr/bin/env kotlin\n$cell"))
        assertEquals(listOf(3), lines("SH1", "#!/usr/bin/env kotlin\n$cell"))
        assertEquals(listOf(2), lines("SH3", "#!/usr/bin/env kotlin\nfun f(o: Any) = synchronized(o) { 1 }\n"))
    }

    @Test
    fun `a block comment opener on the shebang line does not swallow the code`() {
        assertEquals(listOf(3), lines("SH1", "#!/usr/bin/env /*\n$cell// */\n"))
        assertEquals(listOf(4), lines("SH2", "#!/usr/bin/env /*\n$cell// */\n"))
    }

    @Test
    fun `a byte order mark before the shebang changes nothing`() {
        assertEquals(listOf(3), lines("SH1", "\uFEFF#!/bin/sh /*\n$cell// */\n"))
    }

    @Test
    fun `a string or raw string opener on the shebang line does not swallow the code`() {
        assertEquals(listOf(3), lines("SH1", "#!/bin/sh \"\"\"\n$cell"))
    }

    @Test
    fun `a synchronized call after a shebang with an opener is a hit`() {
        assertEquals(listOf(2), lines("SH3", "#!/bin/sh /*\nfun f(o: Any) = synchronized(o) { 1 }\n// */\n"))
    }

    @Test
    fun `a line comment marker inside the shebang line is no suppression marker`() {
        assertEquals(listOf(3), lines("SH1", "#!/bin/sh // low-level-sync: hot-path - not a comment of Kotlin code\n$cell"))
    }
}
