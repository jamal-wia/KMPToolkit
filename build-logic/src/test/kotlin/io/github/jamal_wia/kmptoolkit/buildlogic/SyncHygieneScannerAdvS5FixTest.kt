package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 5 fixer tests for the invariants behind the six suspects: the tokenizer's `newlineBefore` is Kotlin's statement-ending
 * line break (not a raw one), and an annotation or a label is a prefix, never an operand or a callee.
 */
class SyncHygieneScannerAdvS5FixTest {
    private fun lines(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == rule }.map { it.line }

    private fun body(statement: String): String =
        "class A { @Volatile var c = 0\n fun f(a: A, o: Any, arr: IntArray) {\n$statement\n } }\n"

    @Test
    fun `a lambda inside parentheses turns the line break rule back on`() {
        assertEquals(emptyList(), lines("SH2", body("run(1, { c\n++ })")))
        assertEquals(listOf(3), lines("SH2", body("run(1, { c ++ })")))
        assertEquals(listOf(3), lines("SH2", body("run(1, (c\n++))")))
    }

    @Test
    fun `the line break rule is back on after the parenthesis closes`() {
        assertEquals(emptyList(), lines("SH2", body("val y = (1)\nc\n++")))
        assertEquals(emptyList(), lines("SH2", body("arr[0]\nc\n--")))
    }

    @Test
    fun `a block comment with a slash slash inside is still one comment`() {
        assertEquals(listOf(3), lines("SH2", body("c /* // x\n */ ++")))
        assertEquals(emptyList(), lines("SH2", body("c // /* x\n++")))
    }

    @Test
    fun `an annotated prefix operator inside a call or after a label is a hit`() {
        assertEquals(listOf(3), lines("SH2", body("println(@Suppress(\"x\") ++c)")))
        assertEquals(listOf(3), lines("SH2", body("@kotlin.Suppress(\"x\") ++c")))
        assertEquals(listOf(3), lines("SH2", body("l@ @Suppress(\"x\") --c")))
    }

    @Test
    fun `a call argument list after an ordinary name is still no assignment target`() {
        assertEquals(emptyList(), lines("SH2", body("f(c)++")))
        assertEquals(emptyList(), lines("SH2", body("if (c) ++o")))
    }

    @Test
    fun `a hash bang line that is not the first line is no comment`() {
        val text: String = "package p\n#!/bin/sh \"\"\"\nclass A { @Volatile var c = 0 }\n"
        // The raw string opened on line 2 swallows the class: only the first line is a shebang.
        assertEquals(emptyList(), lines("SH1", text))
    }
}
