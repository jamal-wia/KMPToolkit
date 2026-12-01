package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Unit S round 8, scale and shapes that hold: the scanner reads very large and very deeply nested input to its end (a
 * hit placed after it is still found), reads every line-break style and a byte order mark alike, and registers an
 * accessor-form name under the headers that its member-scope rule reads correctly.
 */
class SyncHygieneScannerAdvS8Test {

    private fun scan(text: String): List<Pair<String, Int>> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).map { it.rule to it.line }

    /** "Every loop is iterative: no input can overflow the stack": nesting of every kind, then one hit. */
    @Test
    fun `a hit after very deep nesting is still found`() {
        val depth = 100_000
        val tail = "\n@Volatile var c = 0\n"
        val sh1: List<Pair<String, Int>> = listOf("SH1" to 2)
        assertEquals(sh1, scan("/*".repeat(depth) + "*/".repeat(depth) + tail), "block comments")
        assertEquals(sh1, scan("val s = " + "\"\${".repeat(depth) + "1" + "}\"".repeat(depth) + tail), "templates")
        assertEquals(sh1, scan("val s = " + "(".repeat(depth) + "1" + ")".repeat(depth) + tail), "parentheses")
        assertEquals(sh1, scan("class A {".repeat(depth) + "}".repeat(depth) + tail), "class bodies")
        assertEquals(emptyList(), scan("/*".repeat(depth) + "*/".repeat(depth - 1) + tail), "control: still inside")
    }

    /** "A parenthesised target" and "one hit per occurrence": deep targets and many statements. */
    @Test
    fun `deep targets and very many statements are each counted`() {
        val depth = 100_000
        assertEquals(
            listOf("SH2" to 1),
            scan("fun f() { " + "(".repeat(depth) + "a.value" + ")".repeat(depth) + "++ }"),
        )
        val count = 50_000
        assertEquals(
            (2..count + 1).map { "SH2" to it },
            scan("fun f() {\n" + "a.value += 1\n".repeat(count) + "}\n"),
        )
        assertEquals(emptyList(), scan("fun f() {\n" + "a.value.hashCode()\n".repeat(count) + "}\n"), "control")
    }

    /** "`line` follows `String.lines()` (a lone CR is a line break too)" and "a byte order mark is whitespace". */
    @Test
    fun `line break styles and a byte order mark give the same report`() {
        val lf = "class A {\n@Volatile var c = 0\nfun f() {\n// sync-hygiene-ignore: SH2 not-a-cell Foo\nc++\nc++\n}\n}\n"
        val expected: List<Pair<String, Int>> = listOf("SH1" to 2, "SH2" to 6)
        for (text in listOf(lf, lf.replace("\n", "\r\n"), lf.replace("\n", "\r"), "﻿" + lf.replace("\n", "\r\n"))) {
            assertEquals(expected, scan(text))
        }
        assertEquals(emptyList(), scan(""))
        assertEquals(emptyList(), scan("﻿"))
    }

    /** "a `var` at the top level or directly in a class, interface, object or enum entry body". */
    @Test
    fun `accessor names register under delegating headers read to their body`() {
        val body = "    var x: Int\n        get() = cell.value\n        set(v) {}\n    fun f() { x++ }\n}\n"
        for (head in listOf(
            "class A : B by Bi",
            "class A : B by (object : B {})",
            "class A(b: B?) : B by b ?: run({ Bi })",
            "class A(on: Boolean) : B by if (on) Bi else Bi",
            "class A(on: Boolean) : B by when { on -> Bi; else -> Bi }",
            "class A<T> : B by Bi where T : Any",
        )) {
            assertEquals(listOf("SH2" to 5), scan("$head {\n$body"), head)
        }
        assertEquals(
            emptyList(),
            scan("fun get(b: () -> Unit) = b()\nfun f(cell: Box) {\n    var x = 0\n    get() { println(cell.value) }\n    x++\n}\n"),
            "control: a local variable has no getter",
        )
    }
}
