package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 3 (rule-model adversary against the token model, decision D-26). Every test names the sentence of the
 * `SyncHygieneScanner` KDoc or of the CONTRIBUTING SH1-SH3 rows it checks. All are pure functions over in-memory text.
 */
class SyncHygieneScannerAdvS3Test {
    private val fake: String = "jvmMain/kotlin/p/Fake.kt"
    private val use: String = "jvmMain/kotlin/p/Use.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFile: String = "class Fake { var clock: Long by stateCell(0L)\n"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }

    private fun all(vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).map { "${it.file.substringAfterLast('/')}:${it.line}:${it.rule}" }

    /** Inserts a block comment into every plain-whitespace gap between two code tokens (never inside a string). */
    private fun withComments(text: String): String {
        val t: List<Token> = SyncHygieneTokenizer.tokenize(text).tokens
        val sb = StringBuilder()
        var last = 0
        for (k in 0 until t.size - 1) {
            val a: Token = t[k]
            val b: Token = t[k + 1]
            if (a.kind == TokenKind.STRING || a.kind == TokenKind.TPL_CLOSE || b.start <= a.end) continue
            val gap: String = text.substring(a.end, b.start)
            if (gap.isNotEmpty() && gap.all { it == ' ' || it == '\t' }) {
                sb.append(text, last, a.end).append("/* x */")
                last = a.end
            }
        }
        return sb.append(text, last, text.length).toString()
    }

    // KDoc: "Spaces, line breaks and comments between tokens do not matter".
    @Test
    fun `a block comment in every gap between tokens changes no result`() {
        val files: List<List<Pair<String, String>>> = listOf(
            listOf(main to "@field:JvmField @Volatile var a = 0\n@[JvmField Volatile] var b = 0\nsynchronized(l) { }\n@Synchronized fun f() {}"),
            listOf(fake to cellFile + " fun a() { clock++; --clock; clock += 1; clock = clock + 1; this.clock = (this.clock - 1) }\n}"),
            listOf(fake to cellFile + "}", use to "fun f(a: Fake, x: Any) {\n a.clock++\n ++a.clock\n (x as Fake).clock -= 2\n a.clock = a.clock * 2\n foo().bar[0]!!.clock++ }"),
            listOf(main to "import java.util.concurrent.Semaphore\nval s = Semaphore(1)\nval l = java . util . concurrent . locks . ReentrantLock()\ntypealias V = kotlin.concurrent.Volatile"),
            listOf(main to "// low-level-sync: hot-path - why\nval l = ReentrantLock()\nval m = AtomicInt(0)"),
        )
        for ((index, module) in files.withIndex()) {
            val expected: List<String> = all(*module.toTypedArray())
            assertEquals(expected, all(*module.map { it.first to withComments(it.second) }.toTypedArray()), "module $index")
            assert(index == 4 || expected.isNotEmpty()) { "control: module $index must have hits" }
        }
    }

    // KDoc: "A named argument (`copy(count = count + 1)`) and an initialiser (`val count = count + 1`) assign nothing".
    @Test
    fun `named arguments defaults and initialisers are no self assignments in any position`() {
        val src: String = cellFile +
            " fun a() = copy(clock = clock + 1)\n" +
            " fun b() = copy(\n  x = 1,\n  clock = clock + 1,\n )\n" +
            " fun c(clock: Long = clock + 1) {}\n" +
            " fun d() { val clock = clock + 1; var other: Long = clock + 1 }\n" +
            " fun e() = Foo<Int>(clock = clock - 1)\n" +
            " fun f() = bar(*xs, clock = clock * 2)\n" +
            " fun g() { if (clock == clock + 1 || clock <= clock - 1) {} }\n" +
            "}"
        assertEquals(emptyList(), rules("SH2", fake to src))
        assertEquals(listOf("Fake.kt:2"), rules("SH2", fake to cellFile + " fun a() { if (x) clock = clock + 1 }\n}"))
    }

    // KDoc: "any receiver chain: `a.b`, `f()`, `xs[0]`, `a!!`, `(a as B)`, `run { a }`".
    @Test
    fun `receiver chains with generics safe calls indexes and lambdas are hits`() {
        val shapes: List<String> = listOf(
            "foo<Int>(1).clock++",
            "Fake<Int>().clock++",
            "a?.b!!.clock++",
            "xs[i][j].clock--",
            "list.first { it.ok }.clock += 2",
            "run { a }.clock++",
            "a.b(c, d)\n   .e()\n   .clock++",
            "a.b.c.d.clock = a.b.c.d.clock + 1",
            "++a!!.clock",
        )
        for (shape in shapes) {
            assertEquals(listOf("Use.kt:2"), rules("SH2", fake to cellFile + "}", use to "fun f() {\n $shape\n}").filter { it.startsWith("Use") }.map { it.substringBefore(':') + ":2" }.distinct(), shape)
        }
    }

    // CONTRIBUTING SH2: "a `not-a-cell` marker that covers no hit fails as stale", "covers only its own line or the next code line".
    @Test
    fun `a not-a-cell marker below or two code lines above its hit is stale and the hit stays`() {
        val decl: Pair<String, String> = fake to cellFile + "}"
        assertEquals(
            listOf("Use.kt:2:SH2", "Use.kt:3:SH-SUPPRESSION"),
            all(decl, use to "fun f(a: Fake) {\n a.clock++\n // sync-hygiene-ignore: SH2 not-a-cell Foo\n}"),
        )
        assertEquals(
            listOf("Use.kt:2:SH-SUPPRESSION", "Use.kt:4:SH2"),
            all(decl, use to "fun f(a: Fake) {\n // sync-hygiene-ignore: SH2 not-a-cell Foo\n val x = 1\n a.clock++\n}"),
        )
        assertEquals(emptyList(), all(decl, use to "fun f(a: Fake) {\n // sync-hygiene-ignore: SH2 not-a-cell Foo\n\n // note\n a.clock++\n}"))
    }

    // CONTRIBUTING SH2: guarded-by "on the same line or up to 3 lines above": the window is exactly three lines.
    @Test
    fun `a guarded-by marker covers three lines below it and not four`() {
        val decl: Pair<String, String> = fake to cellFile + "}"
        assertEquals(emptyList(), all(decl, use to "fun f(a: Fake) {\n // sync-hygiene-ignore: SH2 guarded-by lock\n\n\n a.clock++\n}"))
        assertEquals(listOf("Use.kt:6:SH2"), all(decl, use to "fun f(a: Fake) {\n // sync-hygiene-ignore: SH2 guarded-by lock\n\n\n\n a.clock++\n}"))
    }

    // KDoc: comments, string text and character literals are never code; the expression of a template is.
    @Test
    fun `lexer corner cases do not swallow or invent code`() {
        assertEquals(listOf("Main.kt:3"), rules("SH1", main to "/* outer /* inner */ still outer @Volatile var a = 0 */\nval ok = 1\n@Volatile var y = 0"))
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "val q = '\"'; val e = '\\\\'; val s = '\\''; @Volatile var x = 0"))
        assertEquals(listOf("Main.kt:2"), rules("SH1", main to "val s = \"\"\"a \${ \"}\" + \"\"\"b \${ '}' } c\"\"\" } d\"\"\"\n@Volatile var x = 0"))
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "@Volatile var a = 0\n/* never closed\n@Volatile var b = 0"))
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "@Volatile var a = 0\nval s = \"\"\"never closed\n@Volatile var b = 0"))
        assertEquals(listOf("Main.kt:2", "Main.kt:3", "Main.kt:4"), rules("SH1", main to "val a = 1\r\n@Volatile var x = 0\r@Volatile var y = 0\n@Volatile var z = 0"))
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "val s = \"\${ synchronized(l) { 1 } }\""))
        assertEquals(emptyList(), rules("SH3", main to "val s = \"synchronized(l) \\\${ReentrantLock()} \$AtomicInt\""))
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "val s = \$\$\"\${AtomicInt} \$\${ReentrantLock()}\""))
    }

    // KDoc: "a byte order mark is whitespace"; a BOM, CRLF and a lone CR keep the line numbers of a hit.
    @Test
    fun `line numbers survive BOM CRLF and a lone CR before the hit`() {
        assertEquals(listOf("Main.kt:4"), rules("SH3", main to "﻿import a.B\r\n\r\n\rval l = ReentrantLock()"))
    }

    // KDoc: "a backtick-quoted name is one identifier ... matched by its content".
    @Test
    fun `a backtick name containing a quote slash or dollar neither starts a string nor a comment`() {
        assertEquals(listOf("Main.kt:2"), rules("SH1", main to "fun `a\"b`() {}\n@Volatile var z = 0"))
        assertEquals(listOf("Main.kt:2"), rules("SH1", main to "fun `x//y`() {}\n@Volatile var z = 0"))
        assertEquals(listOf("Main.kt:3"), rules("SH1", main to "fun `a/*b`() {}\nfun `c\$d`() {}\n@Volatile var z = 0"))
    }

    // CONTRIBUTING SH3: "kotlin.concurrent.atomics" and a bare Semaphore only with its import; kotlinx one is a high-level tool.
    @Test
    fun `semaphore flavours`() {
        assertEquals(listOf("Main.kt:2"), rules("SH3", main to "import java.util.concurrent.*\nval s = Semaphore(1)"))
        assertEquals(emptyList(), rules("SH3", main to "import java.util.concurrent.*\nimport kotlinx.coroutines.sync.Semaphore\nval s = Semaphore(1)"))
        assertEquals(emptyList(), rules("SH3", main to "val s = Semaphore(1)"))
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "val s = java.util.concurrent.Semaphore(1)"))
    }

    // KDoc SH2: "by stateCell( ... (the `var` may be up to three lines above the delegate)": exactly three, not two, not four.
    @Test
    fun `the var may sit three lines above its delegate and not four`() {
        val user: Pair<String, String> = use to "fun f(fk: Fake) { fk.clock++ }"
        assertEquals(listOf("Use.kt:1"), rules("SH2", fake to "class Fake { var clock: Long\n\n\n by stateCell(0L) }", user))
        assertEquals(emptyList(), rules("SH2", fake to "class Fake { var clock: Long\n\n\n\n by stateCell(0L) }", user))
    }
}
