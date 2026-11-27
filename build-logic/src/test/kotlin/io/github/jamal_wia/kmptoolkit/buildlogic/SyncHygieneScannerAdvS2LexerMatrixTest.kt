package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 lexer matrix (unit S, character lexer-adversary). Contract sentence checked, from the scanner KDoc: "comments
 * (line, block and KDoc, nested), string literals (plain, raw, with `${...}` templates, also multi-dollar strings) and
 * character literals are blanked, so a sentence that mentions `@Volatile` never counts", and a backtick-quoted name is
 * blanked unless its content is a plain identifier.
 *
 * Every pair of lexical "decoys" (a string, raw string, comment, backtick name, character literal, template, in all their
 * hard spellings) is written into one file, each decoy carrying a payload (a real primitive or read-modify-write). A decoy
 * either hides its payload (inside a string or comment) or exposes it (inside a template, or next to the decoy as code). A
 * final guard line holds the same payload as plain code and must always be reported: that proves no decoy left the lexer in
 * a string or comment state. Fully deterministic (no randomness); the failing pair is named in the message.
 */
class SyncHygieneScannerAdvS2LexerMatrixTest {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    /** [text] holds `%P%` where the payload goes; [visible]: the payload stays code (a hit is expected on its line). */
    private data class Decoy(val text: String, val visible: Boolean)

    private val decoys: List<Decoy> = listOf(
        Decoy("\"%P%\"", false),
        Decoy("\"\"\"%P%\"\"\"", false),
        Decoy("\"\"\"a \"q\" \"\"%P%\"\" b\"\"\"", false),
        Decoy("/* %P% */", false),
        Decoy("/* /* %P% */ */", false),
        Decoy("/** %P% */", false),
        Decoy("/* \" %P% */", false),
        Decoy("/* ` %P% */", false),
        Decoy("/* // %P% */", false),
        Decoy("`it does %P% a`", false),
        Decoy("\"\\\"%P%\\\"\"", false),
        Decoy("\"\\\\%P%\"", false),
        Decoy("\"\$x %P% \${y} %P%\"", false),
        Decoy("\"\${\"%P%\"}\"", false),
        Decoy("\"\${'}'} %P%\"", false),
        Decoy("\"\${ `a b` } %P%\"", false),
        Decoy("\"\${ /* %P% */ 1 }\"", false),
        Decoy("\$\$\"%P% \${%P%} \$\${1}\"", false),
        Decoy("\$\$\$\"\"\"%P% \$\${%P%} \"\"\"", false),
        Decoy("\"`%P%`\"", false),
        Decoy("\"\"\"`%P%`\"\"\"", false),
        Decoy("\"a`b %P%\"", false),
        Decoy("\"\${ \"a\${ \"%P%\" }b\" }\"", false),
        Decoy("\"\"\"\${ \"}\" } %P%\"\"\"", false),
        Decoy("\"\${ listOf(1).map { it + 1 } } %P%\"", false),
        Decoy("\"\${ '\"' } %P%\"", false),
        Decoy("\"\${ \"\\\"\" } %P%\"", false),
        Decoy("\"\"\"\${ \"\"\"x\"\"\" } %P%\"\"\"", false),
        Decoy("\"\\u0041 %P%\"", false),
        Decoy("\"\\\"\" + \"%P%\"", false),
        Decoy("\"\\\${%P%}\"", false),
        Decoy("'`' + \"%P%\"", false),
        Decoy("`x` + \"%P%\"", false),
        // Noise without a payload: none of these may leave the lexer in a wrong state.
        Decoy("'`'", false), Decoy("'\\''", false), Decoy("'\"'", false), Decoy("'/'", false), Decoy("'*'", false),
        Decoy("'$'", false), Decoy("'{'", false), Decoy("'}'", false), Decoy("'\\\\'", false), Decoy("\"`\"", false),
        Decoy("\"\$\"", false), Decoy("\"{\"", false), Decoy("\"}\"", false), Decoy("`a`", false), Decoy("``", false),
        Decoy("`x y`", false), Decoy("`a'b`", false), Decoy("`a\"b`", false), Decoy("`a/*b`", false), Decoy("`a//b`", false),
        Decoy("`a\${b`", false), Decoy("`'`", false),
        // The payload is code here.
        Decoy("\"\${%P%}\"", true),
        Decoy("\"\"\"\${%P%}\"\"\"", true),
        Decoy("\"a \${ \"b \${ %P% } c\" } d\"", true),
        Decoy("\$\$\"\${x} \$\${%P%}\"", true),
        Decoy("\"\${ '}' ; %P% }\"", true),
        Decoy("\"\${ /* x */ %P% }\"", true),
        Decoy("\"\${ `a b` ; %P% }\"", true),
        Decoy("\"\"\"a \${ \"}\" ; %P% } b\"\"\"", true),
        Decoy("\"\${ \"\\\"\" ; %P% }\"", true),
        Decoy("\"\${ listOf('\\u0041','}') ; %P% }\"", true),
        Decoy("val a = 1; %P%", true),
        Decoy("/* c */ %P%", true),
        Decoy("'x'; %P%", true),
        Decoy("\"s\" + %P%", true),
        Decoy("`a b`; %P%", true),
        Decoy("`a b` /* ` */ ; %P%", true),
        Decoy("'`'; %P%", true),
        Decoy("\"`\"; %P%", true),
        Decoy("\"\"\"`\"\"\"; %P%", true),
    )

    /** Decoys that span lines or run to the end of the line, so they are only ever placed on lines of their own. */
    private val ownLine: List<Decoy> = listOf(
        Decoy("/*\n %P% \n*/", false),
        Decoy("\"\"\"\n%P%\n\${1}\n%P%\n\"\"\"", false),
        Decoy("\"\${ // %P%\n 1 }\"", false),
        Decoy("\"\${\n%P%\n}\"", true),
        Decoy("\"\"\"\n\${\n%P%\n}\n\"\"\"", true),
        Decoy("\"\${ // }\n 1 }\"", false),
        Decoy("// %P%", false),
        Decoy("val a = 1 `", false),
        Decoy("val a = 1 ` ; %P%", true),
        Decoy("// ` %P%", false),
        Decoy("x // \"\"\" %P%", false),
    )

    private fun lineHits(rule: String, files: List<Pair<String, String>>): List<Int> =
        SyncHygieneScanner.scanModule(files).filter { it.rule == rule }.map { it.line }.sorted()

    private fun runMatrix(payload: String, rule: String, filesFor: (String) -> List<Pair<String, String>>) {
        val all: List<Decoy> = decoys + ownLine
        fun check(parts: List<Decoy>, sameLine: Boolean) {
            val text: StringBuilder = StringBuilder()
            val expected: MutableList<Int> = mutableListOf()
            var line: Int = 1
            if (sameLine) {
                text.append(parts.joinToString(" ") { it.text.replace("%P%", payload) }).append('\n')
                // SH2 reports one hit per line, SH1 and SH3 one per occurrence.
                if (rule == "SH2") {
                    if (parts.any { it.visible }) expected += 1
                } else {
                    repeat(parts.count { it.visible }) { expected += 1 }
                }
                line += 1
            } else {
                for (part in parts) {
                    val t: String = part.text.replace("%P%", payload)
                    if (part.visible) expected += line + t.lines().indexOfFirst { it.contains(payload) }
                    text.append(t).append('\n')
                    line += t.count { it == '\n' } + 1
                }
            }
            text.append(payload)
            expected += line
            val source: String = text.toString()
            assertEquals(expected.sorted(), lineHits(rule, filesFor(source)), "$rule, same line = $sameLine, source:\n$source")
        }
        for (a in all) {
            check(listOf(a), false)
            for (b in all) {
                check(listOf(a, b), false)
                // An open backtick pairs with any later backtick on its own line, so it is only combined across lines.
                val inlineOnly: Boolean = listOf(a, b).none { it.text.contains("\n") || it.text.contains("//") || it.text.startsWith("val a = 1 `") }
                if (inlineOnly) check(listOf(a, b), true)
            }
        }
    }

    @Test
    fun `every pair of decoys leaves SH3 hits only where the payload is code`() {
        runMatrix("synchronized(l) {}", "SH3") { listOf(main to it) }
    }

    @Test
    fun `every pair of decoys leaves SH2 hits only where the payload is code`() {
        runMatrix("u.clock++", "SH2") { listOf(fake to cell, use to it) }
    }

    @Test
    fun `every pair of decoys leaves SH1 hits only where the payload is code`() {
        runMatrix("@Volatile var z = 0", "SH1") { listOf(main to it) }
    }
}
