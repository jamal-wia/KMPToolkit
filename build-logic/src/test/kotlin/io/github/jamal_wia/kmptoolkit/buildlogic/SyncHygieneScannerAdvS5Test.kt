package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 5 (lexer-adversary + catalogue) tests that pass on the scanner: Kotlin 2.4 syntax the earlier rounds did not use,
 * the round 4 fixes attacked from new sides, and the invariant behind every "comments between tokens" sentence of the KDoc
 * ("Spaces, line breaks and comments between tokens do not matter, except where Kotlin itself ends a statement at a line break").
 * Every input is legal on kotlinc 2.4.21 (the project's compiler); the ones the compiler only warns about say so.
 */
class SyncHygieneScannerAdvS5Test {
    private fun lines(rule: String, text: String, path: String = "commonMain/kotlin/p/F.kt"): List<Int> =
        SyncHygieneScanner.scan(path, text).filter { it.rule == rule }.map { it.line }

    /** A class declaring the cell `c` (line 1), `fun f(...)` opening on line 2; [statement] starts on line 3. */
    private fun body(statement: String): String =
        "class A { @Volatile var c = 0\n fun f(a: A, o: Any, arr: IntArray) {\n$statement\n } }\n"

    // ---------------------------------------------------------------------------------------------------------------
    // Kotlin 2.4 syntax around a cell and around the primitives
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `a read-modify-write in a when guard is a hit and its twin without a cell is not`() {
        val guard = "class A { @Volatile var c = 0\n fun f(v: Any) = when (v) { is Int if c++ > 0 -> 1\n else -> 2 } }\n"
        assertEquals(listOf(2), lines("SH2", guard))
        val plain = "class A { var c = 0\n fun f(v: Any) = when (v) { is Int if c++ > 0 -> 1\n else -> 2 } }\n"
        assertEquals(emptyList(), lines("SH2", plain), "control: no cell")
    }

    @Test
    fun `non-local break and continue labels do not hide the statement that follows`() {
        val text = "class A { @Volatile var c = 0\n fun f() { outer@ for (i in 0..1) { for (j in 0..1) { if (j == 1) continue@outer\n c++ } } } }\n"
        assertEquals(listOf(3), lines("SH2", text))
        val breaking = "class A { @Volatile var c = 0\n fun f(xs: List<Int>) { xs.forEach { if (it == 2) return@forEach\n c-- } } }\n"
        assertEquals(listOf(3), lines("SH2", breaking))
    }

    @Test
    fun `context parameters and contracts around synchronized`() {
        assertEquals(listOf(2), lines("SH3", "context(a: String)\nfun f(o: Any) = synchronized(o) { 1 }\n"))
        val contract = "import kotlin.contracts.*\nfun f(o: Any) {\n  synchronized(o) { }\n  contract { callsInPlace(o as () -> Unit) }\n}\n"
        assertEquals(listOf(3), lines("SH3", contract))
        assertEquals(emptyList(), lines("SH3", "context(a: String)\nfun f(o: Any) = o.toString() + a\n"), "control: no primitive")
    }

    @Test
    fun `a nested typealias of Volatile is counted once at the typealias`() {
        assertEquals(listOf(1), lines("SH1", "class A { typealias V = Volatile }\n"))
        assertEquals(emptyList(), lines("SH1", "class A { typealias V = Deprecated }\n"), "control")
    }

    @Test
    fun `an explicit backing field of a val and a file annotation are no primitives`() {
        val text = "@file:Suppress(\"x\")\npackage p\nclass A {\n  val s: Any\n    field = Any()\n}\n"
        assertEquals(emptyList(), lines("SH1", text))
        assertEquals(emptyList(), lines("SH2", text))
        assertEquals(emptyList(), lines("SH3", text))
    }

    @Test
    fun `a KDoc code fence holds no code`() {
        val text = "/**\n * ```\n * @Volatile var c = 0\n * synchronized(x) { }\n * ```\n */\nclass A\n"
        for (rule in listOf("SH1", "SH2", "SH3")) assertEquals(emptyList(), lines(rule, text), rule)
        assertEquals(listOf(8), lines("SH1", text + "@Volatile var d = 0\n"), "control: code after the KDoc")
    }

    @Test
    fun `multi-dollar templates are code only with enough dollars`() {
        assertEquals(listOf(2), lines("SH2", "class A { @Volatile var c = 0\n fun f() = \"\${c++}\" }\n"), "plain template")
        assertEquals(emptyList(), lines("SH2", "class A { @Volatile var c = 0\n fun f() = \"\$c++\" }\n"), "short template is text")
        assertEquals(emptyList(), lines("SH2", "class A { @Volatile var c = 0\n fun f() = \$\$\"\${c++}\" }\n"), "two dollars: one is text")
        assertEquals(listOf(2), lines("SH2", "class A { @Volatile var c = 0\n fun f() = \$\$\"\$\${c++}\" }\n"), "two dollars open it")
        assertEquals(listOf(2), lines("SH2", "class A { @Volatile var c = 0\n fun f() = \"\"\"\${c++}\"\"\" }\n"), "raw template")
    }

    @Test
    fun `nested block comments and a form feed between tokens`() {
        assertEquals(listOf(3), lines("SH2", body("c /* a /* b */ c */ ++")))
        assertEquals(listOf(3), lines("SH2", body("c\u000C++")))
        assertEquals(emptyList(), lines("SH2", body("/* c++ /* c++ */ c++ */ val x = 1")), "all three increments are comment text")
    }

    @Test
    fun `Greek and dollar identifiers are names`() {
        val greek = "class A { @Volatile var α = 0\n fun f() { α++ } }\n"
        assertEquals(listOf(2), lines("SH2", greek))
        val dollar = "class A { @Volatile var a\$b = 0\n fun f() { a\$b++ } }\n"
        assertEquals(listOf(2), lines("SH2", dollar))
        assertEquals(emptyList(), lines("SH2", "class A { @Volatile var a\$b = 0\n fun f() { a++ } }\n"), "control: another name")
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Round 4 fixes, attacked from new sides
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `a parenthesised target after a keyword that starts a statement is a hit`() {
        assertEquals(listOf(3), lines("SH2", body("if (a == o) (c)++")), "after an if header")
        assertEquals(listOf(3), lines("SH2", body("while (a == o) (c)--")), "after a while header")
        assertEquals(listOf(3), lines("SH2", body("if (a == o) { } else (c) += 1")), "after else")
        assertEquals(listOf(3), lines("SH2", body("when (o) { 1 -> (c)++ else -> { } }")), "after an arrow")
        assertEquals(listOf(3), lines("SH2", body("((c)) += 1")), "doubly parenthesised")
        assertEquals(listOf(3), lines("SH2", body("(a.c)++")), "parenthesised qualified name")
    }

    @Test
    fun `a call argument list is no assignment target`() {
        assertEquals(emptyList(), lines("SH2", body("arr.size(c)\n arr.get(c)")), "calls with the cell as an argument")
        assertEquals(emptyList(), lines("SH2", body("val y = id(c) + 1")), "an argument and an operator")
    }

    @Test
    fun `an annotated or labelled statement keeps its hit`() {
        assertEquals(listOf(3), lines("SH2", body("l@ c++")))
        assertEquals(listOf(3), lines("SH2", body("@Suppress(\"x\") c++")))
        assertEquals(listOf(3), lines("SH2", body("l@ c += 1")))
        assertEquals(listOf(3), lines("SH2", body("@Suppress(\"x\") c = c + 1")))
    }

    @Test
    fun `a typealias of an alias of Volatile and a star import of the other Semaphore`() {
        val alias = "import kotlin.concurrent.Volatile as Vol\ntypealias V = Vol\n"
        assertEquals(listOf(2), lines("SH1", alias))
        val kotlinxFirst = "import kotlinx.coroutines.sync.*\nimport java.util.concurrent.*\nfun f() = Semaphore(1)\n"
        assertEquals(emptyList(), lines("SH3", kotlinxFirst), "two star imports: the scan stays silent")
        val explicit = "import java.util.concurrent.Semaphore\nimport kotlinx.coroutines.sync.*\nfun f() = Semaphore(1)\n"
        assertEquals(listOf(3), lines("SH3", explicit), "an explicit JVM import beats a star import")
    }

    @Test
    fun `a self-assignment through a receiver with a trailing lambda is one statement`() {
        // KDoc: the self-assignment `x = x <op> ...` also with a receiver chain of calls and lambdas ("`run { a }`").
        assertEquals(listOf(3), lines("SH2", body("a { }.c = a { }.c + 1")))
        assertEquals(listOf(3), lines("SH2", body("a.also { }.c = a.also { }.c * 2")))
        assertEquals(emptyList(), lines("SH2", body("a { }.c = b { }.c + 1")), "control: another receiver is another cell")
    }

    @Test
    fun `a prefix operator on an element or a call result is no increment of the cell`() {
        // `++c[0]` writes an element of the array the cell holds, `++c()` is not an assignment: neither rewrites `c`.
        assertEquals(emptyList(), lines("SH2", body("++c[0]")))
        assertEquals(emptyList(), lines("SH2", body("--c[1]")))
        assertEquals(emptyList(), lines("SH2", body("++c!!")), "an operand with a postfix `!!` is no variable")
        assertEquals(listOf(3), lines("SH2", body("++c")), "control: the cell itself")
        assertEquals(listOf(3), lines("SH2", body("--a.c")), "control: the qualified cell")
    }

    @Test
    fun `an accessor-form cell with a nullable receiver is registered under its own name`() {
        // CONTRIBUTING SH2 / KDoc: "an extension property too".
        val text = "var Fake?.count: Int\n    get() = cell.value\n    set(v) { cell.value = v }\nfun g(a: Fake?) { a.count++ }\n"
        assertEquals(listOf(4), lines("SH2", text))
        val other = "var Fake?.count: Int\n    get() = cell.value\n    set(v) { cell.value = v }\nfun g(a: Fake?) { a.other++ }\n"
        assertEquals(emptyList(), lines("SH2", other), "control: another name")
        // A space between the question mark and the dot is legal (kotlinc 2.4.21): two tokens, not the safe-call operator.
        val spaced = "var Fake? .count: Int\n    get() = cell.value\n    set(v) { cell.value = v }\nfun g(a: Fake?) { a.count++ }\n"
        assertEquals(listOf(4), lines("SH2", spaced))
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Metamorphic: a decoration between tokens that holds no line break changes nothing
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `a same-line comment or tab between the tokens of a statement changes nothing`() {
        val gaps: List<String> = listOf("", " ", "\t", "/**/", " /* c */ ", " /* /* n */ */ ", "/***/", "\u000C")
        val shapes: List<(String) -> String> = listOf(
            { g -> "c${g}++" },
            { g -> "--${g}c" },
            { g -> "c${g}+=${g}1" },
            { g -> "c${g}=${g}c${g}+${g}1" },
            { g -> "a${g}.${g}c${g}++" },
            { g -> "a${g}?.${g}c${g}-=${g}2" },
            { g -> "(${g}c${g})${g}++" },
            { g -> "a${g}.${g}c${g}=${g}a${g}.${g}c${g}*${g}2" },
        )
        for ((index, shape) in shapes.withIndex()) {
            for (gap in gaps) {
                val statement: String = shape(gap)
                assertEquals(listOf(3), lines("SH2", body(statement)), "shape $index gap '$gap': $statement")
            }
        }
    }
}
