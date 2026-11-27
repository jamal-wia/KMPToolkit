package io.github.jamal_wia.kmptoolkit.buildlogic

import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Round 2 seeded fuzz (unit S). Contract sentences checked, from `SyncHygieneScanner.stripNonCode`: "Line breaks are kept,
 * so the result has the same line count and column positions as the input" (also for `lineCommentsOnly`: "Same line
 * structure as [stripNonCode]"), and the task's implicit contract that a scan of any text, however broken, never throws.
 * The texts are random sequences of the lexically hard tokens (backticks, quotes, dollars, braces, comment openers, CR/LF).
 */
class SyncHygieneScannerAdvS2FuzzTest {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private val tokens: List<String> = listOf(
        "`", "\"", "\"\"\"", "'", "\\", "$", "$$", "{", "}", "/*", "*/", "//", "\n", "\r\n", " ", "a", "clock", ".", "++",
        "@Volatile", "synchronized(", ")", "(", "=", "+", "1", "var ", "by stateCell(", "@", "[", "]", "<", ">", "!!", "?.", ";",
        "import ", "x.clock = x.clock + 1", "\${", "$\"", "@[", "Volatile", "\u0000", "\uFEFF", "é", "\t",
    )

    private fun newlines(text: String): List<Int> = text.indices.filter { text[it] == '\n' }

    private fun render(text: String): String = text.replace("\n", "\\n").replace("\r", "\\r")

    @Test
    fun `blanking keeps the length and every line break and a scan never throws`() {
        val seed: Long = 20261127L
        val random: Random = Random(seed)
        var scanned: Int = 0
        var withHits: Int = 0
        repeat(4000) { iteration ->
            val text: String = buildString { repeat(1 + random.nextInt(40)) { append(tokens[random.nextInt(tokens.size)]) } }
            val context: String = "seed=$seed iteration=$iteration text=${render(text)}"
            val code: String = SyncHygieneScanner.stripNonCode(text)
            val comments: String = SyncHygieneScanner.lineCommentsOnly(text)
            assertEquals(text.length, code.length, "stripNonCode length, $context")
            assertEquals(text.length, comments.length, "lineCommentsOnly length, $context")
            assertEquals(newlines(text), newlines(code), "stripNonCode line breaks, $context")
            assertEquals(newlines(text), newlines(comments), "lineCommentsOnly line breaks, $context")
            // A character that survives in the code projection is the original one at the same column.
            for (i in text.indices) {
                assertTrue(code[i] == text[i] || code[i] == ' ', "stripNonCode only blanks, column $i, $context")
                assertTrue(comments[i] == text[i] || comments[i] == ' ', "lineCommentsOnly only blanks, column $i, $context")
            }
            val violations: List<SyncHygieneViolation> =
                SyncHygieneScanner.scanModule(listOf(fake to cell, use to text, main to text))
            scanned++
            if (violations.isNotEmpty()) withHits++
        }
        // Control: the generator does produce texts with hits, so "never throws" is not vacuous.
        assertEquals(4000, scanned)
        assertTrue(withHits > 50, "the fuzz must reach the matchers (seed=$seed): only $withHits of $scanned texts had a hit")
    }
}
