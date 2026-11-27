package io.github.jamal_wia.kmptoolkit.buildlogic

import java.util.concurrent.TimeUnit
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Round 4 (contract-lawyer and lexer-adversary against the token model). Every test names the sentence of the
 * `SyncHygieneScanner` KDoc, of its `scanModule` KDoc or of the CONTRIBUTING SH1-SH3 rows it checks. All are pure
 * functions over in-memory text; the hostile-input tests run on a daemon thread under a hard real-time bound.
 */
class SyncHygieneScannerAdvS4Test {
    private val main: String = "commonMain/kotlin/p/F.kt"
    private val other: String = "commonMain/kotlin/p/U.kt"

    private fun all(vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).map { "${it.file.substringAfterLast('/')}:${it.line}:${it.rule}" }

    private fun sh2(text: String, path: String = main): List<Int> =
        SyncHygieneScanner.scan(path, text).filter { it.rule == "SH2" }.map { it.line }

    private fun sh3(text: String, path: String = main): List<Int> =
        SyncHygieneScanner.scan(path, text).filter { it.rule == "SH3" }.map { it.line }

    private val volatileCell: String = "class F { @Volatile var count = 0\n"

    private fun inClass(body: String): String = volatileCell + body + "\n}\n"

    // KDoc SH3: "`java.util.concurrent.Semaphore` (a bare `Semaphore` only in a file that imports it; kotlinx.coroutines'
    // one is a high-level tool ...)": the import that names the type decides.
    @Test
    fun `a bare Semaphore follows the import that names it`() {
        assertEquals(listOf(2), sh3("import java.util.concurrent.*\nval s = Semaphore(1)\n"), "star import of the JVM package")
        assertEquals(listOf(3), sh3("import java.util.concurrent.*\nimport kotlinx.coroutines.sync.Semaphore as KS\nval s = Semaphore(1)\n"), "an aliased kotlinx import does not hide a JVM star import")
        assertEquals(emptyList(), sh3("import java.util.concurrent.*\nimport kotlinx.coroutines.sync.Semaphore\nval s = Semaphore(1)\n"), "explicit kotlinx import wins over the JVM star import")
        assertEquals(emptyList(), sh3("import kotlinx.coroutines.sync.Semaphore\nval s = Semaphore(1)\n"), "control: kotlinx alone")
        assertEquals(listOf(1), sh3("val s = java.util.concurrent.Semaphore(1)\n"), "qualified JVM name needs no import")
        assertEquals(emptyList(), sh3("val s = kotlinx.coroutines.sync.Semaphore(1)\n"), "qualified kotlinx name is a high-level tool")
    }

    // KDoc SH2: "`var x: T get() = xCell.value` ... a getter that lies within three lines of the `var`": a return type of
    // several tokens must not hide the getter (kills a type-scan bound that is too small).
    @Test
    fun `an accessor getter with a multi token return type still registers the cell`() {
        val text: String = "class F { private val c = MutableStateFlow(mapOf<String, Int>())\n" +
            "  var m: Map<String, Int>\n    get(): Map<String, Int> = c.value\n    set(v) { c.value = v }\n" +
            "  fun f() { m += \"a\" to 1 }\n}\n"
        assertEquals(listOf(5), sh2(text))
        val control: String = text.replace("get(): Map<String, Int> = c.value", "get() = c.value")
        assertEquals(listOf(5), sh2(control), "control: the short getter")
    }

    // KDoc scanModule: "A named argument (`copy(count = count + 1)`) and an initialiser ... assign nothing".
    @Test
    fun `named arguments after comments lambdas type arguments and annotations are not self-assignments`() {
        assertEquals(emptyList(), sh2(inClass("  fun f() { g(\n     1, // c\n     count = count + 1) }")))
        assertEquals(emptyList(), sh2(inClass("  fun f() = g(a = 1, count = count + 1)")))
        assertEquals(emptyList(), sh2(inClass("  fun f() = g({ }, count = count + 1)")))
        assertEquals(emptyList(), sh2(inClass("  @Foo(a = 1, count = count + 1) fun f() {}")))
        assertEquals(emptyList(), sh2(inClass("  fun f() = g<Int>(count = count + 1)")))
        assertEquals(emptyList(), sh2(inClass("  fun f() = g(/* x */ count = count + 1)")))
        assertEquals(listOf(2), sh2(inClass("  fun f() { count = count + 1 }")), "control: the real self-assignment")
    }

    // KDoc SH2: "`x++`, `x--`, `++x`, `--x`, `x += `, ... and the self-assignment" in every statement position.
    @Test
    fun `read-modify-writes in every expression position`() {
        val shapes: List<Pair<String, Int>> = listOf(
            "  fun f() { @Suppress(\"x\") count++ }" to 2,
            "  fun f() { l@ count++ }" to 2,
            "  fun f() { count /* c */ ++ }" to 2,
            "  fun f(a: Boolean) { if (a) {} else count = count + 1 }" to 2,
            "  fun f(a: Int) { when (a) { 1 -> count = count + 1 } }" to 2,
            "  fun f(a: IntArray) { a[count++] = 1 }" to 2,
            "  fun f() { g(++count, --count) }" to 2,
            "  fun f() { count++.toString() }" to 2,
            "  fun f() { while (count++ < 3) {} }" to 2,
            "  val l = { a: Int -> ++count }" to 2,
            "  fun f(a: Int?) = a ?: ++count" to 2,
            "  fun f(a: Int) = a + ++count" to 2,
            "  fun f() = \"a\${count++}b\"" to 2,
            "  fun f() = \"\"\"\n \${ count += 1 }\n\"\"\"" to 3,
            "  fun f() = \"\${ run { count = count + 1 } }\"" to 2,
        )
        for ((shape, line) in shapes) {
            assertEquals(listOf(line), sh2(inClass(shape)), "shape: $shape")
        }
    }

    // KDoc: "a name declared `@Volatile` (the declaration may start up to three lines below the annotation)": declaration
    // shapes of the annotated name.
    @Test
    fun `declaration shapes of an annotated cell`() {
        assertEquals(listOf(1), sh2("class F(@Volatile var count: Int) { fun f() { count++ } }\n"), "constructor parameter")
        assertEquals(listOf(3), sh2("class F { @Volatile var\n   count = 0\n  fun f() { count++ } }\n"), "name on the next line")
        assertEquals(listOf(2), sh2("@Volatile var <T> List<T>.count: Int get() = 0 set(v) {}\nfun f(l: List<Int>) { l.count++ }\n"), "extension property")
        assertEquals(listOf(2), sh2("class F { @Volatile var `object` = 0\n fun f() { `object`++ } }\n"), "backtick keyword name")
        val soft: List<String> = SyncHygieneScanner.scan(main, "class F { @Volatile var value = 0; @Volatile var field = 0; @Volatile var out = 0; @Volatile var data = 0\n fun f() { value++; field++; out++; data++ } }\n").map { it.rule }
        assertEquals(listOf("SH1", "SH1", "SH1", "SH1", "SH2"), soft, "four soft keyword names, the four RMW are one report line")
    }

    // KDoc scanModule: "in any other file of the module only the qualified form ... counts, any receiver chain".
    @Test
    fun `qualified forms reach declarations in other files`() {
        val decl: Pair<String, String> = main to "class F { @Volatile var count = 0 }\n"
        assertEquals(listOf("U.kt:1:SH2"), all(decl, other to "fun f(a: F) { ++a.count }\n").filter { it.endsWith("SH2") })
        assertEquals(emptyList(), all(decl, other to "fun f() { count++ }\n").filter { it.endsWith("SH2") }, "a bare name in another file is never a hit")
        assertEquals(emptyList(), all(decl, other to "fun F.f() { this.count++ }\n").filter { it.endsWith("SH2") }, "this. in another file is a different class")
        val top: Pair<String, String> = main to "package p\n@Volatile var counter = 0\n"
        assertEquals(listOf("U.kt:1:SH2"), all(top, other to "fun f() { p.counter++ }\n").filter { it.endsWith("SH2") }, "package-qualified top-level cell")
        val companion: Pair<String, String> = main to "class F { companion object { @Volatile var counter = 0 } }\n"
        assertEquals(listOf("U.kt:1:SH2"), all(companion, other to "fun f() { F.counter += 2 }\n").filter { it.endsWith("SH2") }, "companion cell")
        val parent: Pair<String, String> = main to "open class F { @Volatile var counter = 0 }\n"
        assertEquals(listOf("U.kt:1:SH2"), all(parent, other to "class G : F() { fun f() { super.counter++ } }\n").filter { it.endsWith("SH2") }, "super.")
    }

    // KDoc SH3: a qualified name "may hold spaces or line breaks around its dots", comments between tokens do not matter.
    @Test
    fun `qualified primitives with broken dots and aliases`() {
        assertEquals(listOf(1), sh3("val l = java.util.concurrent.locks\n    .ReentrantLock()\n"))
        assertEquals(listOf(1), sh3("val l = java.util.concurrent.locks./* c */ReentrantLock()\n"))
        assertEquals(listOf(2), sh3("import kotlin.jvm.Synchronized as Sync\n@Sync fun f() {}\n"))
        assertEquals(emptyList(), sh3("import java.util.concurrent.locks.ReentrantLock as Guard\nval x = foo.Guard\n"), "an alias after a connector is another member")
        assertEquals(emptyList(), sh3("import java.util.concurrent.locks.ReentrantLock as Guard\nval x = foo().Guard\n"), "an alias after a call and a connector is another member")
        assertEquals(emptyList(), sh3("import java.util.concurrent.*\nval x = foo().Semaphore\n"), "a bare Semaphore after a call and a connector is another member")
        assertEquals(listOf(2), sh3("import java.util.concurrent.locks.ReentrantLock as Guard\nval x = Guard()\n"), "control: the alias itself")
        assertEquals(emptyList(), sh3("val f = ::synchronized\n"), "a callable reference is no call")
        assertEquals(emptyList(), sh3("fun f() { synchronized\n (this) { } }\n"), "a line break before the parenthesis ends the call")
        assertEquals(listOf(2), sh3("import kotlin.concurrent.atomics.AtomicIntArray\nval a = AtomicIntArray(3)\n"))
        assertEquals(listOf(1), sh3("val l = `ReentrantLock`()\n"), "a plain backtick name is matched by its content")
        assertEquals(listOf(1), sh3("@Foo(ReentrantLock::class) class A\n"))
        assertEquals(listOf(2, 2), sh3("import java.util.concurrent.atomic.AtomicReference as Ref\nval r: Ref<List<Int>> = Ref(listOf())\n"), "two uses of the alias")
        assertEquals(emptyList(), sh3("val a = atomic(0)\n"), "kotlinx.atomicfu is outside the listed vocabulary")
    }

    // CONTRIBUTING: SH3 "in production source sets only", SH1 "in main and test source sets".
    @Test
    fun `source set rules`() {
        val lock: String = "val l = java.util.concurrent.locks.ReentrantLock()\n"
        assertEquals(emptyList(), sh3(lock, "jvmTest/kotlin/F.kt"))
        assertEquals(emptyList(), sh3(lock, "test/kotlin/F.kt"))
        assertEquals(emptyList(), sh3(lock, "androidInstrumentedTest/kotlin/F.kt"))
        assertEquals(listOf(1), sh3(lock, "testFixtures/kotlin/F.kt"), "testFixtures is neither `test` nor `...Test`")
        assertEquals(listOf(1), sh3(lock, "commonMain/kotlin/F.kt"))
        assertEquals(listOf(1), SyncHygieneScanner.scan("jvmTest/kotlin/F.kt", "@Volatile var x = 0\n").filter { it.rule == "SH1" }.map { it.line })
    }

    // KDoc: "Suppression markers are read only from real `//` line comments": a marker in a string, a block comment or
    // KDoc is none; the window is the same line and the three lines above.
    @Test
    fun `marker placement and window`() {
        val sync: String = "@Synchronized fun f() {}\n"
        val marker: String = "// low-level-sync: hot-path - because\n"
        assertEquals(listOf(4), sh3("val s = \"\"\"\n$marker\"\"\"\n$sync"), "a marker inside a raw string is no marker")
        assertEquals(listOf(3), sh3("/* $marker */\n$sync"), "a marker inside a block comment is no marker")
        assertEquals(emptyList(), sh3("$marker\n$sync"), "marker two lines above")
        assertEquals(emptyList(), sh3("$marker\n\n$sync"), "marker three lines above")
        assertEquals(listOf(5), sh3("$marker\n\n\n$sync"), "marker four lines above no longer covers")
        assertEquals(emptyList(), sh3("@Synchronized /* c */ fun f() {} // low-level-sync: hot-path - because\n"), "trailing marker after a block comment")
        assertEquals(emptyList(), sh3("//\tlow-level-sync: hot-path - because\n$sync"), "a tab after the slashes")
        assertEquals(emptyList(), sh3("/// low-level-sync: hot-path - because\n$sync"), "a third slash is part of the comment text")
    }

    // KDoc: "`not-a-cell <Type>` (the receiver's real type, a type name)"; a lowercase or generic name is malformed.
    @Test
    fun `not-a-cell needs a type name`() {
        for (bad in listOf("foo", "List<Int>")) {
            val rules: List<String> = SyncHygieneScanner.scan(main, "// sync-hygiene-ignore: SH2 not-a-cell $bad\nval x = 1\n").map { it.rule }
            assertEquals(listOf(SyncHygieneScanner.SUPPRESSION_RULE), rules, "type text '$bad' is malformed")
        }
        assertEquals(emptyList(), SyncHygieneScanner.scan(main, "// sync-hygiene-ignore: SH2 guarded-by lock\nval x = 1\n").map { it.rule }, "a guarded-by marker is never stale")
    }

    // KDoc tokenizer: "a byte order mark is whitespace", empty and degenerate files do not throw.
    @Test
    fun `degenerate files`() {
        assertEquals(emptyList(), all(main to ""))
        assertEquals(emptyList(), all(main to "﻿"))
        assertEquals(listOf("F.kt:1:SH1"), all(main to "﻿@Volatile var x = 0\n"))
        assertEquals(emptyList(), all(main to "// low-level-sync: hot-path - because\r@Synchronized fun f() {}\r"), "lone CR marker window")
        assertEquals(emptyList(), all(main to "class A { val s = \"abc \${ x + \"\"\" raw \${ '"))
        SyncHygieneScanner.scanModule(emptyList())
    }


    // KDoc: "Spaces, line breaks and comments between tokens do not matter, except where Kotlin itself ends a statement at a
    // line break": a lone CR is a line break (kills a newline test that only knows LF).
    @Test
    fun `a lone CR before the operator ends the statement`() {
        assertEquals(emptyList(), sh2("class F { @Volatile var count = 0\r  fun f() { count = count\r+ 1 }\r}\r"), "lone CR")
        assertEquals(emptyList(), sh2("class F { @Volatile var count = 0\n  fun f() { count = count\n+ 1 }\n}\n"), "LF")
        assertEquals(emptyList(), sh2("class F { @Volatile var count = 0\r\n  fun f() { count = count\r\n+ 1 }\r\n}\r\n"), "CRLF")
        assertEquals(listOf(2), sh2("class F { @Volatile var count = 0\r  fun f() { count = count +\r 1 }\r}\r"), "control: the operator stays on the line of the first operand")
    }


    // KDoc SH1: "use-site forms with or without a space after the colon (`@field:Volatile`)": every Kotlin use-site target
    // (kills a target list that lost one entry). SH3 counts the same forms of `@Synchronized`.
    @Test
    fun `every use-site target of the annotations is counted`() {
        for (target in listOf("file", "property", "field", "get", "set", "receiver", "param", "setparam", "delegate")) {
            assertEquals(listOf(1), SyncHygieneScanner.scan(main, "@$target:Volatile var x = 0\n").filter { it.rule == "SH1" }.map { it.line }, "@$target:Volatile")
            assertEquals(listOf(1), SyncHygieneScanner.scan(main, "@$target: Volatile var x = 0\n").filter { it.rule == "SH1" }.map { it.line }, "@$target: Volatile")
            assertEquals(listOf(1), sh3("@$target:Synchronized fun f() {}\n"), "@$target:Synchronized")
        }
    }


    // KDoc: "`import` and `package` headers (up to `;` or the line end) are skipped": a second header after a `;` is a header too.
    @Test
    fun `a header after a semicolon is skipped`() {
        assertEquals(emptyList(), sh3("import a.B; import java.util.concurrent.atomic.AtomicInteger\n"))
        assertEquals(emptyList(), sh3("package p; import java.util.concurrent.locks.ReentrantLock\n"))
        assertEquals(listOf(1), sh3("import a.B; val l = java.util.concurrent.locks.ReentrantLock()\n"), "control: code after the headers is scanned")
    }

    private fun bounded(seconds: Long, work: () -> List<SyncHygieneViolation>): List<SyncHygieneViolation> {
        val pool = Executors.newSingleThreadExecutor { r -> Thread(r).also { it.isDaemon = true } }
        try {
            return pool.submit(Callable { work() }).get(seconds, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    // UNIT attack 6: hostile inputs must neither throw nor run away (control: each output is a list, the cell still found).
    @Test
    fun `hostile inputs of unusual characters finish`() {
        val n = 100_000
        val decl: Pair<String, String> = main to "class F { @Volatile var clock = 0 }\n"
        val bodies: Map<String, String> = linkedMapOf(
            "nul" to "\u0000".repeat(n),
            "surrogates" to "\ud800".repeat(n),
            "bom" to "﻿".repeat(n),
            "template opens" to "\"\${".repeat(n),
            "lt gt pairs" to "a<".repeat(n) + ">".repeat(n),
            "unclosed block comments" to "/*".repeat(n),
            "raw string quotes" to "\"\"\"".repeat(n),
            "at brackets" to "@[".repeat(n),
        )
        for ((name, body) in bodies) {
            val result: List<SyncHygieneViolation> = bounded(60) {
                SyncHygieneScanner.scanModule(listOf(decl, other to "fun f(fk: F) { $body\nfk.clock++ }\n"))
            }
            assertTrue(result.any { it.rule == "SH1" }, "control: the declaration is found ($name)")
            if (name != "unclosed block comments") assertTrue(result.any { it.rule == "SH2" && it.file == other }, "control: the cell RMW after the noise is found ($name)")
        }
    }
}
