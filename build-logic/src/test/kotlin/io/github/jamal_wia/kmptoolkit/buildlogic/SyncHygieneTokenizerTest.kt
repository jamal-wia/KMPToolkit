package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tokenizer cases (unit S round 2, ruling 5 A). Contract sentences checked, from the `SyncHygieneScanner` KDoc: "a backtick-quoted
 * name is one identifier: never a keyword, matched by its content", "spaces, line breaks and comments between tokens do not
 * matter, except where Kotlin itself ends a statement at a line break", "a byte order mark is whitespace", and the lexer's
 * recovery rules (an unterminated string ends at the line end, a lone backtick is punctuation).
 */
class SyncHygieneTokenizerTest {
    private fun tokens(text: String): List<Token> = SyncHygieneTokenizer.tokenize(text).tokens

    private fun shape(text: String): List<String> = tokens(text).map { "${it.kind}:${it.text}" }

    @Test
    fun `a plain backtick name and a test name are both identifiers carrying their content`() {
        val list: List<Token> = tokens("`object` `clock++ works`")
        assertEquals(listOf(TokenKind.IDENT, TokenKind.IDENT), list.map { it.kind })
        assertEquals(listOf("object", "clock++ works"), list.map { it.text })
        assertTrue(list.all { it.backticked })
        assertFalse(tokens("object")[0].backticked)
        assertTrue(tokens("object")[0].isWord("object"))
        assertFalse(list[0].isWord("object"), "a backtick-quoted name is never a keyword")
    }

    @Test
    fun `labels are one token and an annotation at sign is its own token`() {
        assertEquals(listOf("IDENT:this@Fake", "OP:.", "IDENT:clock"), shape("this@Fake.clock"))
        assertEquals(listOf("IDENT:return@forEach"), shape("return@forEach"))
        assertEquals(listOf("IDENT:loop@", "IDENT:for"), shape("loop@ for"))
        assertEquals(listOf("AT:@", "IDENT:Ann", "IDENT:val"), shape("@Ann val"))
    }

    @Test
    fun `numbers keep a range apart and take an exponent sign`() {
        assertEquals(listOf("NUMBER:1", "OP:..", "NUMBER:2"), shape("1..2"))
        assertEquals(listOf("NUMBER:1.5e-3"), shape("1.5e-3"))
        assertEquals(listOf("NUMBER:1", "OP:.", "IDENT:clock"), shape("1.clock"))
    }

    @Test
    fun `the safe call operator and the arrow are single tokens`() {
        assertEquals(listOf("IDENT:a", "OP:?.", "IDENT:clock", "OP:++"), shape("a ?. clock++"))
        assertEquals(
            listOf("IDENT:synchronized", "OP:<", "OP:(", "IDENT:Int", "OP:)", "OP:->", "IDENT:Int", "OP:>", "OP:("),
            shape("synchronized<(Int) -> Int>("),
        )
        assertEquals(listOf("OP:>", "OP:>"), shape(">>"), "generics need a single greater-than token")
    }

    @Test
    fun `a template spanning lines with a closing brace in a char literal and a nested string keeps its tokens`() {
        val text: String = "val s = \"a \${\n  f('}', \"x\${y}\")\n } b\"; z"
        val list: List<Token> = tokens(text)
        val kinds: List<TokenKind> = list.map { it.kind }
        assertEquals(2, kinds.count { it == TokenKind.TPL_OPEN })
        assertEquals(2, kinds.count { it == TokenKind.TPL_CLOSE })
        assertEquals("z", list.last().text)
        val file: TokenizedFile = SyncHygieneTokenizer.tokenize(text)
        val open: Int = kinds.indexOf(TokenKind.TPL_OPEN)
        assertEquals(-1, file.match[open], "template tokens carry no bracket partner")
        assertEquals(0, list[open].line, "a template token sits on the line of its dollar-brace")
        assertEquals(1, list.first { it.text == "y" }.line)
        assertEquals(0, list.count { it.kind == TokenKind.OP && it.text == "}" }, "the closing brace of a template and of a char literal are not code tokens")
    }

    @Test
    fun `a byte order mark is whitespace and the projection keeps it`() {
        val text: String = "﻿import a.B"
        assertEquals(listOf("IDENT:import", "IDENT:a", "OP:.", "IDENT:B"), shape(text))
        assertEquals(text.length, SyncHygieneTokenizer.tokenize(text).code.length)
        assertEquals('﻿', SyncHygieneTokenizer.tokenize(text).code[0])
    }

    @Test
    fun `unclosed constructs never throw and recover as the old lexer did`() {
        assertEquals(listOf("IDENT:a", "OP:`", "IDENT:b"), shape("a `b"))
        // An unterminated plain string ends at its line end; the next line is code again.
        assertEquals(listOf("IDENT:x", "STRING:\"", "IDENT:clock"), shape("x \"abc\nclock"))
        assertEquals(listOf("IDENT:a"), shape("a /* never closed\n b"))
        assertEquals(listOf("STRING:\"", "TPL_OPEN:\${", "IDENT:x"), shape("\"\${x"))
    }

    @Test
    fun `a line break inside a block comment is no newline but one that ends a line comment is`() {
        // Kotlin's parser sees a block comment as whitespace, whatever it holds; a line comment ends at its line break.
        val list: List<Token> = tokens("a /* one\ntwo */ b // c\nd e")
        assertEquals(listOf(true, false, true, false), list.map { it.newlineBefore })
        assertEquals(listOf("a", "b", "d", "e"), list.map { it.text })
    }

    @Test
    fun `a line break inside parentheses or brackets is no newline until a brace opens a block again`() {
        val list: List<Token> = tokens("f(a\nb, [c\nd], { e\nf }\n)\ng")
        assertEquals(
            listOf("f", "(", "a", "b", ",", "[", "c", "d", "]", ",", "{", "e", "f", "}", ")", "g"),
            list.map { it.text },
        )
        // The first token, `f` at the start, is a break; `e`/`f` sit in a block: the break before `f` counts there; `g` follows
        // the closed parenthesis at statement level.
        assertEquals(
            listOf(true, false, false, false, false, false, false, false, false, false, false, false, true, false, false, true),
            list.map { it.newlineBefore },
        )
    }

    @Test
    fun `a multi line raw string does not put a break between it and the following token`() {
        val list: List<Token> = tokens("x = \"\"\"a\nb\"\"\"; y")
        assertEquals(";", list[list.size - 2].text)
        assertFalse(list[list.size - 2].newlineBefore)
    }
}
