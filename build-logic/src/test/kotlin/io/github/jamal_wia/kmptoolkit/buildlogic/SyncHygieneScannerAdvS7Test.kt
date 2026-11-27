package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 7 (catalogue + translation-equivalence) tests that pass on the scanner: the round 6 rules (a read-modify-write on
 * `<receiver>.value`, normalised receivers, the widened getter rule, anchored markers, the new SH3 names) in the lexical
 * positions the round 5 token model treats specially (templates, lambdas, annotations, line breaks, comments). Every input is
 * legal on kotlinc 2.4.21 in the form shown inside a function of a class holding the named flows; each test has a control twin.
 */
class SyncHygieneScannerAdvS7Test {
    private val main = "commonMain/kotlin/p/F.kt"

    private fun hits(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan(main, text).filter { it.rule == rule }.map { it.line }

    private fun inFunction(body: String): String = "fun f(s: Flow, t: Flow) {\n$body\n}\n"

    /** KDoc SH2: "a read-modify-write on the `value` of any receiver", and "a `${'$'}{...}` template is code". */
    @Test
    fun `a value read-modify-write is found in every code position and not in text or comments`() {
        val code: List<String> = listOf(
            "val a = \"\${s.value++}\"",
            "val a = \"\"\"\${s.value++}\"\"\"",
            "run { s.value += 1 }",
            "@Suppress(\"unused\") s.value += 1",
            "label@ s.value += 1",
            "s /* a */ . /* b */ value /* c */ += 1",
            "s\n.value += 1",
            "listOf(s).forEach { it.value-- }",
            "if (true) ++s.value",
            "s.`value` += 1",
        )
        for (body in code) assertEquals(1, hits("SH2", inFunction(body)).size, body)
        val text: List<String> = listOf(
            "val a = \"s.value++\"",
            "val a = \"\"\"s.value += 1\"\"\"",
            "// s.value++",
            "/* /* nested */ s.value++ */ val a = 1",
            "val a = \"\\\${s.value++}\"",
            "val a = \$\$\"\${s.value++}\"",
            "fun `s value++`() = Unit",
        )
        for (body in text) assertEquals(emptyList(), hits("SH2", inFunction(body)), "control: $body")
    }

    /** KDoc: the receivers of `x = x <op>` are compared after dropping a leading `this.`, parentheses and `!!`, `?.` read as `.`. */
    @Test
    fun `normalised receivers match across breaks and comments and different receivers do not`() {
        val same: List<String> = listOf(
            "this.s.value = s.value + 1",
            "s.value = this.s.value + 1",
            "s!!.value = (s).value + 1",
            "((s)).value = s /* x */ . value + 1",
            "s.value = s\n.value + 1",
            "s?.value = s.value + 1",
            "a.b.value = this.a?.b.value or 1",
            "s.value = (s.value\n+ 1)",
        )
        for (body in same) assertEquals(1, hits("SH2", inFunction(body)).size, body)
        val different: List<String> = listOf(
            "s.value = t.value + 1",
            "a.s.value = s.value + 1",
            "s.value = a.s.value + 1",
            "m[0].value = m[1].value + 1",
            "f(s).value = f(t).value + 1",
            "s.value = s.value\n+t.value",
            "s.value = s.value ?: 1",
        )
        for (body in different) assertEquals(emptyList(), hits("SH2", inFunction(body)), "control: $body")
    }

    /** KDoc SH2: the getter "reads `.value` of any receiver anywhere in its body", with brackets and dot breaks inside it. */
    @Test
    fun `a getter body reading value through brackets and dot breaks registers the name`() {
        val getters: List<String> = listOf(
            "get() = c.value",
            "get() =\n c.value",
            "get() = c\n .value",
            "get() = run {\n c.value\n }",
            "get() = maxOf(\n 1,\n c.value\n )",
            "get() {\n val v = c.value\n return v }",
            "get(): Int /* t */ = (c).value",
            "@Suppress(\"x\") get() = c?.value ?: 0",
        )
        for (getter in getters) {
            val declared = "class A {\n var x: Int\n  $getter\n set(v) {}\n fun f() { x++ }\n}\n"
            assertEquals(1, hits("SH2", declared).size, getter)
            val control: String = declared.replace("value", "other")
            assertEquals(emptyList(), hits("SH2", control), "control: $getter")
        }
    }

    /** KDoc SH3: the names added by the round 6 rules, in templates, lambdas, annotations and not in comments or strings. */
    @Test
    fun `synchronized collections, LockSupport and imported atomics functions count in code positions only`() {
        val imports = "import kotlin.concurrent.atomics.atomicArrayOfNulls\nimport java.util.Collections.synchronizedList\n"
        val uses: List<String> = listOf(
            "val a = \"\${LockSupport.park()}\"",
            "val a = run { Collections.synchronizedMap(m) }",
            "val a = java.util.Collections\n .synchronizedSet(s)",
            "val a = atomicArrayOfNulls<Int>(1)",
            "val a = synchronizedList(l)",
            "val a = ::atomicArrayOfNulls",
        )
        for (use in uses) assertEquals(listOf(3), hits("SH3", imports + use), use)
        val silent: List<String> = listOf(
            "// LockSupport.park()",
            "val a = \"Collections.synchronizedMap(m)\"",
            "val a = x.atomicArrayOfNulls<Int>(1)",
            "val a = x.synchronizedList(l)",
        )
        for (use in silent) assertEquals(emptyList(), hits("SH3", imports + use), "control: $use")
        assertEquals(emptyList(), hits("SH3", "val a = atomicArrayOfNulls<Int>(1)"), "control: no import")
    }

    /** KDoc: "A marker opens its line comment"; a block comment before it on the line is not part of the line comment. */
    @Test
    fun `a marker opens its line comment also after a block comment and inside a template`() {
        val body = "val a = LockSupport.park()"
        for (marker in listOf("/* b */ // low-level-sync: hot-path - x", "/* b\n */ //low-level-sync: hot-path - x", "/// low-level-sync: hot-path - x")) {
            assertEquals(emptyList(), hits("SH3", "$marker\n$body"), marker)
        }
        for (marker in listOf("// /* */ low-level-sync: hot-path - x", "/* low-level-sync: hot-path - x */", "// - low-level-sync: hot-path - x")) {
            assertEquals(1, hits("SH3", "$marker\n$body").size, "control: $marker")
        }
    }

    /** KDoc SH2: the receivers are compared token by token: a receiver that only begins like the other one is another receiver. */
    @Test
    fun `a left receiver that is a prefix of the right one is another receiver`() {
        assertEquals(emptyList(), hits("SH2", inFunction("a.value = a.b.value + 1")))
        assertEquals(listOf(2), hits("SH2", inFunction("a.b.value = a.b.value + 1")), "control: the whole receiver")
    }

    /** KDoc SH2: the getter "reads `.value` of any receiver anywhere in its body": the body, not what stands around it. */
    @Test
    fun `the getter body ends at its own end and continues after a trailing dot`() {
        fun declared(accessors: String): String = "class A {\n var x: Int\n  $accessors\n fun f() { x++ }\n fun g() = c.value\n}\n"
        assertEquals(1, hits("SH2", declared("get() = c.\n   holder.value")).size, "a line break after the dot")
        assertEquals(emptyList(), hits("SH2", declared("get() { return other }")), "control: a later read is outside the block body")
        assertEquals(emptyList(), hits("SH2", declared("get() = other; set(v) { c.value = v }")), "control: the setter is no getter body")
        assertEquals(1, hits("SH2", declared("get() { return c.value }")).size, "control: the block body")
    }

    /** KDoc SH3: a function imported by name counts every bare use; under an alias it is the alias that counts. */
    @Test
    fun `an aliased atomics function import counts the alias and not the original name`() {
        val imported = "import kotlin.concurrent.atomics.atomicArrayOfNulls as make\n"
        assertEquals(listOf(2), hits("SH3", imported + "val a = make<Int>(1)"))
        assertEquals(emptyList(), hits("SH3", imported + "val a = atomicArrayOfNulls<Int>(1)"), "control: a function of the module with that name")
    }
}
