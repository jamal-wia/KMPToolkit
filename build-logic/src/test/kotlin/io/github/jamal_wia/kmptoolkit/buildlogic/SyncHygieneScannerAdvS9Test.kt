package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Attacks on [SyncHygieneScanner] from two sides: a text rewritten in an equivalent layout gives the same hits, and
 * code written in the repository's ordinary style is neither lost nor flagged by mistake.
 */
class SyncHygieneScannerAdvS9Test {

    private fun sh2(text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == "SH2" }.map { it.line }

    private fun all(text: String): List<String> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).map { "${it.line}:${it.rule}" }

    private val ordinary: String = """
        import java.util.concurrent.locks.ReentrantLock

        class A {
            @Volatile
            private var count: Int = 0
            private val lock = ReentrantLock()

            var mirrored: Int
                get() = cell.value
                set(value) {
                    cell.value = value
                }

            fun f(other: B) {
                count++
                mirrored += 2
                _state.value =
                    _state.value + 1
                other.flows[0].value -= 1
                synchronized(lock) { count = count + 1 }
            }
        }
    """.trimIndent() + "\n"

    /** KDoc: "Spaces, line breaks and comments between tokens do not matter", a byte order mark is whitespace. */
    @Test
    fun `every line ending, a byte order mark and trailing comments leave the hits unchanged`() {
        val expected: List<String> = listOf(
            "4:SH1", "6:SH3", "15:SH2", "16:SH2", "17:SH2", "19:SH2", "20:SH2", "20:SH3",
        )
        assertEquals(expected, all(ordinary), "control: the plain layout")
        assertEquals(expected, all(ordinary.replace("\n", "\r\n")), "CRLF")
        assertEquals(expected, all(ordinary.replace("\n", "\r")), "CR")
        assertEquals(expected, all("﻿$ordinary"), "byte order mark")
        assertEquals(expected, all(ordinary.replace("\n", " /* c */\n")), "trailing block comments")
        assertEquals(expected, all(ordinary.replace("\n", " // c ++ -- = \"\n")), "trailing line comments")
    }

    /** KDoc SH2: a read-modify-write on the `value` of any receiver, in each of its forms. */
    @Test
    fun `repository receivers are counted in the postfix, prefix, compound and self-assignment forms`() {
        val receivers: List<String> = listOf(
            "_state",
            "this.cells",
            "cells[index]",
            "map.getValue(key)",
            "entries.value[unit.id]?.cancelEpoch",
            "this@Outer.state",
            "(cell as Box)",
            "requireNotNull(holder) { \"missing\" }.state",
        )
        for (receiver in receivers) {
            val text: String = "fun f() {\n" +
                "    $receiver.value++\n" +
                "    ++$receiver.value\n" +
                "    $receiver.value += 1\n" +
                "    $receiver.value = $receiver.value - 1\n" +
                "}\n"
            assertEquals(listOf(2, 3, 4, 5), sh2(text), receiver)
        }
    }

    /** KDoc: comments and string literals are never code, "while the expression inside a `${'$'}{...}` template is". */
    @Test
    fun `a read-modify-write is counted inside a template and not inside literal text`() {
        val dollar = "$"
        val quotes = "\"\"\""
        assertEquals(listOf(2), sh2("fun f() {\n    log(\"n=$dollar{state.value++}\")\n}\n"), "control: template")
        assertEquals(listOf(2), sh2("fun f() {\n    log(${quotes}n=$dollar{state.value++}$quotes)\n}\n"), "raw template")
        assertEquals(emptyList(), sh2("fun f() {\n    log(\"state.value++\")\n}\n"), "plain text")
        assertEquals(emptyList(), sh2("fun f() {\n    log(${quotes}\n    state.value += 1\n    $quotes)\n}\n"), "raw text")
        assertEquals(emptyList(), sh2("fun f() {\n    /* a /* state.value++ */ state.value-- */\n}\n"), "nested comment")
    }

    /** KDoc: a named argument and an initialiser assign nothing; a comparison is not counted. */
    @Test
    fun `named arguments, initialisers and comparisons are not self-assignments`() {
        val text: String = "@Volatile var n: Int = 0\n" +
            "fun f() {\n" +
            "    emit(state.copy(n = n + 1))\n" +
            "    emit(\n        key,\n        n = n + 1,\n    )\n" +
            "    val n = n + 1\n" +
            "    val ok = state.value == state.value + 1\n" +
            "    val most = state.value >= state.value - 1\n" +
            "    n = n + 1\n" +
            "}\n"
        assertEquals(listOf(11), sh2(text), "only the control statement")
    }

    /** KDoc SH2: `by` ends the search, so a delegated variable is not read as an accessor cell. */
    @Test
    fun `a delegated local followed by a get call is not registered`() {
        val call = "    get() { println(cell.value) }\n    n++\n}\n"
        assertEquals(emptyList(), sh2("fun f() {\n    var n by remember(0)\n$call"), "delegated")
        assertEquals(listOf(4), sh2("class A {\n    var n: Int\n$call"), "control: a block getter registers")
    }

    /** KDoc SH2, accessor form: the getter "reads `.value`"; a member whose name only starts like that is another one. */
    @Test
    fun `a getter that reads values or valueOf is not cell backed`() {
        fun body(getter: String): String =
            "class A {\n    var n: Int\n        get() = $getter\n    fun f() { n++ }\n}\n"
        assertEquals(emptyList(), sh2(body("map.values.first()")), "values")
        assertEquals(emptyList(), sh2(body("Mode.valueOf(raw).ordinal")), "valueOf")
        assertEquals(listOf(4), sh2(body("map.value.first()")), "control: value")
    }

    /** KDoc scanModule: in a file that does not declare the name only the qualified form counts, in every source set. */
    @Test
    fun `a cell declared in main is counted through any receiver in a test file`() {
        val main: String = "class Fake {\n    var calls: Int by stateCell(0)\n}\n"
        val test: String = "fun t(fake: Fake, all: List<Fake>) {\n" +
            "    fake.calls++\n" +
            "    all.first().calls += 1\n" +
            "    all[0].calls = all[0].calls + 1\n" +
            "    fake?.calls = fake!!.calls + 1\n" +
            "    ++all.last { it.ready }.calls\n" +
            "    var calls = 0\n" +
            "    calls++\n" +
            "}\n"
        val hits: List<Int> = SyncHygieneScanner.scanModule(
            listOf("commonMain/kotlin/p/Fake.kt" to main, "commonTest/kotlin/p/FakeTest.kt" to test),
        ).filter { it.rule == "SH2" }.map { it.line }
        assertEquals(listOf(2, 3, 4, 5, 6), hits)
    }

    /** KDoc markers: `guarded-by` covers its own line and the three below; a marker in a block comment is none. */
    @Test
    fun `a guarded-by marker covers a wrapped statement and a marker inside a block comment covers nothing`() {
        val marker = "// sync-hygiene-ignore: SH2 guarded-by mutex"
        val wrapped = "    state.value =\n        state.value + 1\n}\n"
        assertEquals(emptyList(), sh2("fun f() {\n    $marker\n$wrapped"))
        assertEquals(listOf(3), sh2("fun f() {\n    /* $marker */\n$wrapped"), "control: block comment")
    }
}
