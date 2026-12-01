package io.github.jamal_wia.kmptoolkit.buildlogic

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * Round 3 fixer tests, adjacent to the breaker's suspects S1-S8: each pins the token-model rule behind the fix, with the
 * negative cases (a false positive fails a consumer build) next to the positive ones. Every test names the sentence of the
 * `SyncHygieneScanner` KDoc or of the CONTRIBUTING SH1-SH3 rows it checks. All are pure functions over in-memory text.
 */
class SyncHygieneScannerAdvS3FixTest {
    private val fake: String = "jvmMain/kotlin/p/Fake.kt"
    private val use: String = "jvmMain/kotlin/p/Use.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFile: String = "class Fake { var clock: Long by stateCell(0L)\n"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }

    private fun kinds(text: String): List<String> = SyncHygieneTokenizer.tokenize(text).tokens.map { "${it.kind}:${it.text}" }

    // ---- S1: `ident@ident` is one token only after a word that takes a label ----------------------------------------

    @Test
    fun `a label after this super return break and continue is one token`() {
        assertEquals(listOf("IDENT:this@Fake", "OP:.", "IDENT:clock"), kinds("this@Fake.clock"))
        assertEquals(listOf("IDENT:super@Base"), kinds("super@Base"))
        assertEquals(listOf("IDENT:return@run", "NUMBER:1"), kinds("return@run 1"))
        assertEquals(listOf("IDENT:break@loop"), kinds("break@loop"))
        assertEquals(listOf("IDENT:continue@loop"), kinds("continue@loop"))
    }

    @Test
    fun `an at sign glued to any other name starts an annotation`() {
        assertEquals(listOf("IDENT:private", "AT:@", "IDENT:Volatile"), kinds("private@Volatile"))
        assertEquals(listOf("IDENT:JvmField", "AT:@", "IDENT:Volatile"), kinds("JvmField@Volatile"))
        // A label definition keeps its token, with a blank or a lambda after it.
        assertEquals(listOf("IDENT:loop@", "IDENT:for"), kinds("loop@ for"))
        assertEquals(listOf("IDENT:lit", "AT:@", "OP:{", "OP:}"), kinds("lit@{}"))
    }

    @Test
    fun `labels named like the primitives are no annotations`() {
        val src = "fun f() = run Volatile@{ return@Volatile 1 }\nfun g() = run Synchronized@{ return@Synchronized 2 }"
        assertEquals(emptyList(), SyncHygieneScanner.scanModule(listOf(main to src)).map { it.rule })
    }

    @Test
    fun `a glued annotation is seen in every counting position`() {
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "private@Volatile var a = 0"))
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "override@Synchronized fun f() {}"))
        // SH3 is not scanned in test source sets, SH1 is.
        assertEquals(emptyList(), rules("SH3", "commonTest/kotlin/p/T.kt" to "internal@Synchronized fun f() {}"))
        assertEquals(listOf("T.kt:1"), rules("SH1", "commonTest/kotlin/p/T.kt" to "internal@Volatile var f = 0"))
    }

    // ---- S2, S3: a statement header is not an operand ---------------------------------------------------------------

    @Test
    fun `a prefix operator after a header or a jump label is a statement of its own`() {
        val body = cellFile + " fun a(c: Boolean) { if (c) ++clock }\n fun b(xs: List<Int>) { for (x in xs) --clock }\n" +
            " fun d(c: Boolean) { do { } while (c) ; ++clock }\n fun e() { run { return@run --clock } }\n}"
        assertEquals(listOf("Fake.kt:2", "Fake.kt:3", "Fake.kt:4", "Fake.kt:5"), rules("SH2", fake to body))
    }

    @Test
    fun `a postfix on a call result and a prefix after a real operand stay what they are`() {
        // `1 + ++clock` is a prefix after an operator (a hit); a call result followed by an operator is not one.
        val body = cellFile + " fun a(): Long { return 1 + ++clock }\n fun b(g: (Boolean) -> Long, c: Boolean): Long = g(c) + 0\n}"
        assertEquals(listOf("Fake.kt:2"), rules("SH2", fake to body))
    }

    @Test
    fun `a parenthesis after a header is a group not a call`() {
        assertEquals(
            listOf("Use.kt:1", "Use.kt:2"),
            rules(
                "SH2", fake to cellFile + "}",
                use to "fun f(x: Any, c: Boolean) { for (i in 0..1) (x as Fake).clock = (x as Fake).clock + 1 }\n" +
                    "fun g(x: Any, c: Boolean) { if (c) (x as Fake).clock = (x as Fake).clock + 1 else (x as Fake).clock = 0 }",
            ),
        )
        // A real call keeps its callee: `h(c)(x as Fake)` is not a header, and a different right receiver is no self-assignment.
        assertEquals(
            emptyList(),
            rules("SH2", fake to cellFile + "}", use to "fun f(x: Any, y: Any, c: Boolean) { if (c) (x as Fake).clock = (y as Fake).clock + 1 }"),
        )
    }

    // ---- S4: a `>` is a type-argument close only when type arguments precede it -------------------------------------

    @Test
    fun `a comparison before a parenthesised receiver is no generic call`() {
        val decl = fake to cellFile + "}"
        assertEquals(listOf("Use.kt:1"), rules("SH2", decl, use to "fun f(x: Any, a: Long, b: Long) = a < b && b > (x as Fake).clock++"))
        assertEquals(listOf("Use.kt:1"), rules("SH2", decl, use to "fun f(x: Any, a: Long, b: Long) = a > (x as Fake).clock--"))
        // A generic call as the receiver still is one.
        assertEquals(listOf("Use.kt:2"), rules("SH2", decl, use to "fun <T> g(): Fake = TODO()\nfun f() = g<Int>().clock++"))
    }

    @Test
    fun `a conjunction or a sum before the greater-than is not a type argument list`() {
        val decl = fake to cellFile + "}"
        assertEquals(listOf("Use.kt:1"), rules("SH2", decl, use to "fun f(x: Any, a: Long, b: Long, c: Long) = a < b || c > (x as Fake).clock++"))
        assertEquals(listOf("Use.kt:1"), rules("SH2", decl, use to "fun f(x: Any, a: Long, c: Long) = a < 1 + 2 && c > (x as Fake).clock--"))
    }

    // ---- S5: a line comment ends at any line break -------------------------------------------------------------------

    @Test
    fun `a lone CR ends a line comment and an unterminated string and a backtick name`() {
        assertEquals(listOf("Main.kt:2"), rules("SH1", main to "val s = \"open\r@Volatile var x = 0"))
        assertEquals(listOf("Main.kt:2"), rules("SH1", main to "val `open\r@Volatile var x = 0"))
        // A comment keeps everything up to the break, a CRLF is one break, and a marker comment still works.
        assertEquals(emptyList(), rules("SH1", main to "// @Volatile var x = 0\r\n// @Volatile var y = 0"))
        assertEquals(emptyList(), rules("SH3", main to "// low-level-sync: hot-path - why\r@Synchronized fun f() {}"))
        // The window is three lines, counted with the lone CRs: three breaks are covered, four are not.
        assertEquals(emptyList(), rules("SH3", main to "// low-level-sync: hot-path - why\r\r\r@Synchronized fun f() {}"))
        assertEquals(listOf("Main.kt:5"), rules("SH3", main to "// low-level-sync: hot-path - why\r\r\r\r@Synchronized fun f() {}"))
    }

    // ---- S6: markers survive any character in their text -------------------------------------------------------------

    @Test
    fun `a marker covers whatever its reason holds and a bad category still fails`() {
        for (sep in listOf(" ", " ", "\u0085", "\u000B", "\u000C")) {
            assertEquals(emptyList(), SyncHygieneScanner.scan(main, "// low-level-sync: hot-path - a${sep}b\n@Synchronized fun f() {}").map { it.rule })
        }
        // A bad category is still malformed (and the hit stays), with or without such a character.
        assertEquals(
            listOf("SH-SUPPRESSION", "SH3"),
            SyncHygieneScanner.scan(main, "// low-level-sync: whatever - a b\n@Synchronized fun f() {}").map { it.rule }.sorted(),
        )
        // An ignore marker with a separator after the keyword words is malformed, not invisible.
        assertEquals(
            listOf("SH-SUPPRESSION"),
            SyncHygieneScanner.scan(main, "// sync-hygiene-ignore: SH2 guarded").map { it.rule },
        )
    }

    // ---- S7: only a decimal literal has an exponent -----------------------------------------------------------------

    @Test
    fun `an exponent sign is part of a decimal literal only`() {
        assertEquals(listOf("NUMBER:0xE", "OP:+", "IDENT:x"), kinds("0xE+x"))
        assertEquals(listOf("NUMBER:0XfE", "OP:-", "IDENT:x"), kinds("0XfE-x"))
        assertEquals(listOf("NUMBER:1e+5"), kinds("1e+5"))
        assertEquals(listOf("NUMBER:1.5E-3"), kinds("1.5E-3"))
        assertEquals(listOf("NUMBER:2e", "OP:+", "IDENT:x"), kinds("2e+x"))
        assertEquals(listOf("NUMBER:0b1", "OP:+", "IDENT:x"), kinds("0b1+x"))
    }

    // ---- S8: one long line costs time linear in its length -----------------------------------------------------------

    private val pool: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r).also { it.isDaemon = true } }

    /** Scans [text] on a daemon thread with a hard real-time bound; a linear scan needs about a second for any size used here. */
    private fun scanWithin(seconds: Long, label: String, text: String): List<SyncHygieneViolation> {
        val job = pool.submit(Callable { SyncHygieneScanner.scanModule(listOf(main to text)) })
        try {
            return job.get(seconds, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            job.cancel(true)
            fail("$label: ${text.length} characters were not scanned within $seconds s (a quadratic scan needs more than a minute)")
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
    }

    @Test
    fun `a long line of delegates is scanned within the bound`() {
        // 200 000 delegates with no `var` before them: the back search must not walk the line per delegate (about 4 minutes quadratic).
        val hits = scanWithin(30, "by stateCell", "by stateCell(0) ".repeat(200_000))
        assertEquals(emptyList(), hits.map { it.rule })
    }

    @Test
    fun `a long line of annotations is scanned within the bound`() {
        // 300 000 annotations with a declaration only at the very end: each must find it in constant time.
        val hits = scanWithin(30, "@Volatile", "@Volatile ".repeat(300_000) + "var x = 0")
        assertEquals(300_000, hits.count { it.rule == "SH1" })
    }

    @Test
    fun `a long line of backtick names is scanned within the bound`() {
        val hits = scanWithin(30, "backtick", "`a` ".repeat(1_000_000))
        assertEquals(emptyList(), hits.map { it.rule })
    }

    @Test
    fun `a long line of unmatched backticks and long names is scanned within the bound`() {
        scanWithin(30, "lone backtick", "` ".repeat(1) + "x ".repeat(1_000_000))
        scanWithin(30, "long backtick name", "`" + "a b ".repeat(500_000) + "`")
    }

    @Test
    fun `the results of a long line are the results of the short one`() {
        // Control: the fast paths answer what the walk answered; a var within three lines is found, one four lines above is not.
        val near = "var a: Int\n\n\nby stateCell(0)\nfun f() { a++ }"
        val far = "var a: Int\n\n\n\nby stateCell(0)\nfun f() { a++ }"
        assertEquals(listOf("Main.kt:5"), rules("SH2", main to near))
        assertEquals(emptyList(), rules("SH2", main to far))
        val ann = "@Volatile\n\n\nvar b = 0\nfun f() { b++ }"
        val annFar = "@Volatile\n\n\n\nvar b = 0\nfun f() { b++ }"
        assertEquals(listOf("Main.kt:5"), rules("SH2", main to ann))
        assertEquals(emptyList(), rules("SH2", main to annFar))
    }
}
