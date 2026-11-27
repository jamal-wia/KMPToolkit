package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 contract cases (unit S, characters lexer-adversary and contract-lawyer): legal Kotlin spellings the round 1
 * tests did not pin, each tied to the sentence of `SyncHygieneScanner` KDoc, CONTRIBUTING.md (SH1-SH3 table) or
 * plans/sync-hygiene-delegate-rmw-ruling.md it checks. All of these are green on the round 2 base; the SUSPECT cases are
 * kept apart in adversarial/S/suspects/r2-*.
 */
class SyncHygieneScannerAdvS2ContractTest {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun hits(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }

    private fun sh2(source: String, declaring: String = cell): List<String> = hits("SH2", fake to declaring, use to source)

    // ---- ruling 2.2: "In any other file of the module: qualified forms only", receivers of every shape ----

    @Test
    fun `qualified receivers of every shape count in another file`() {
        for (receiver in listOf("a?.b!!", "(a ?: b)", "arr[0]", "f { x }?", "(x as Fake)", "super", "a.b?.c", "a !! ", "list.first()")) {
            val source: String = "$receiver.clock++"
            assertEquals(listOf("UseTest.kt:1"), sh2(source), "receiver form: $source")
        }
        assertEquals(listOf("UseTest.kt:2"), sh2("a\n?.clock++"))
        assertEquals(listOf("UseTest.kt:1"), sh2("a?.clock += 1"))
    }

    @Test
    fun `this qualified use in another file never counts`() {
        // ruling 2.4 case 13 ("this.clock++ in another file ... Expect: none"), the plain spelling.
        assertEquals(emptyList(), sh2("this.clock++"))
        assertEquals(emptyList(), sh2("this.clock += 1"))
        assertEquals(emptyList(), sh2("this.clock = this.clock + 1"))
    }

    @Test
    fun `comparisons and reads are never a read-modify-write`() {
        // ruling 2.4 case 15 and the compound-operator list `++ -- += -= *= /= %=`.
        assertEquals(emptyList(), sh2("a.clock == 1\na.clock <= 1\na.clock != 1\nwhen (x) { a.clock -> 1 }\nval y = a.clock + 1"))
        assertEquals(listOf("UseTest.kt:1"), sh2("a.clock %= 2"))
        assertEquals(listOf("UseTest.kt:1"), sh2("a.clock *= 2"))
        assertEquals(listOf("UseTest.kt:1"), sh2("a.clock /= 2"))
    }

    // ---- self assignment: KDoc "x = x <op> ..." with `+ - * / %` ----

    @Test
    fun `self assignment shapes with spacing comments and calls`() {
        assertEquals(listOf("UseTest.kt:1"), sh2("a . clock = a . clock + 1"))
        assertEquals(listOf("UseTest.kt:1"), sh2("a.clock = a.clock /* c */ + 1"))
        assertEquals(listOf("UseTest.kt:1"), sh2("a[i].clock = a[i].clock + 1"))
        assertEquals(listOf("UseTest.kt:1"), sh2("a.b().clock = a.b().clock + 1"))
        assertEquals(listOf("UseTest.kt:1"), sh2("a.clock = (a.clock) + 1"))
        assertEquals(listOf("UseTest.kt:1"), sh2("a.clock = a.clock - -1"))
        assertEquals(listOf("UseTest.kt:1"), sh2("a.clock = a.clock*2"))
        assertEquals(listOf("UseTest.kt:1"), sh2("a.clock = a.clock % 2"))
        assertEquals(listOf("UseTest.kt:1"), sh2("a.clock =\n a.clock + 1"))
        // not a self assignment: a different receiver, a longer name, a comment, an operator on the next line
        assertEquals(emptyList(), sh2("a.clock = b.clock + 1"))
        assertEquals(emptyList(), sh2("a.clock = a.clockSkew + 1"))
        assertEquals(emptyList(), sh2("a.clock = a.clock // c\n"))
        assertEquals(emptyList(), sh2("a.clock = a.clock\n + 1"))
    }

    // ---- lexer: KDoc "a backtick-quoted name is blanked ... and character literals" ----

    @Test
    fun `a backtick or quote inside another literal never swallows the code after it`() {
        for (prefix in listOf(
            "val s = \"`\"", "val s = \"\"\"a`b\"\"\"", "val c = '`'", "// `", "val `a // b` = 1", "fun `it's ok`() {}",
            "fun `say \"x\"`() {}", "val s = \"\${ `a b` }\"", "/* ` */", "val s = \"it's\"", "val c = '\"'", "val c = '\\''",
        )) {
            assertEquals(listOf("UseTest.kt:2"), sh2("$prefix\na.clock++"), "after: $prefix")
        }
        assertEquals(listOf("UseTest.kt:1"), sh2("/* ` */ a.clock++"))
        assertEquals(listOf("UseTest.kt:2"), sh2("val a = 1 `\nb.clock++"))
        assertEquals(listOf("UseTest.kt:3"), sh2("x `\n`foo bar`\na.clock++"))
    }

    @Test
    fun `code inside a template expression is code`() {
        assertEquals(listOf("UseTest.kt:1"), sh2("\"\${a.clock++}\""))
        assertEquals(listOf("UseTest.kt:1"), sh2("\"\"\"\${a.clock++}\"\"\""))
        assertEquals(listOf("UseTest.kt:1"), sh2("val s = \"\${ a.`clock`++ }\""))
        // a simple template is not an expression, and a line comment inside a multi-line template ends at the line
        assertEquals(emptyList(), sh2("\"\$a.clock++\""))
        assertEquals(emptyList(), sh2("val s = \"\${ // c\n 1 }\"\n val z = \"a.clock++\""))
    }

    @Test
    fun `a keyword named cell works through every spelling the contract names`() {
        // KDoc: "(``var `object` by stateCell(0)``, ``f.`object` += 1``): ... it is code".
        assertEquals(listOf("UseTest.kt:1"), hits("SH2", fake to "class Fake { var `in`: Long by stateCell(0L) }", use to "a.`in`++"))
        assertEquals(listOf("UseTest.kt:1"), hits("SH2", fake to "class Fake { @Volatile var `object`: Long = 0 }", use to "a.`object`++"))
        assertEquals(listOf("Fake.kt:2"), hits("SH2", fake to "class Fake { @Volatile var `object`: Long = 0 }\nfun f() { this.`object`++ }"))
    }

    // ---- declarations ----

    @Test
    fun `annotation and delegate declaration shapes register the name`() {
        val subjects: List<String> = listOf(
            "@Volatile var clock = 0",
            "@Volatile\n    // c\n    var clock = 0",
            "class A(\n    @Volatile var clock: Int,\n    var b: Int,\n)",
            "var clock\n    by stateCell(0)",
            "var clock by stateCell /* c */ (0)",
            "var clock: Map<String, Pair<Int, Int>> by stateCell(mapOf())",
            "@Suppress(\"x\") var clock: Int by stateCell<Int>(0)",
        )
        for (declaration in subjects) {
            assertEquals(listOf("UseTest.kt:1"), hits("SH2", fake to declaration, use to "f.clock++"), "declaration: $declaration")
        }
        assertEquals(emptyList(), hits("SH2", fake to "class A(@Volatile private val x: Int, var y: Int)", use to "f.y++"))
        assertEquals(listOf("UseTest.kt:1"), hits("SH2", fake to "var Fake.clock: Int\n get() = cell.value\n set(v) { cell.value = v }", use to "f.clock++"))
    }

    // ---- suppression markers: CONTRIBUTING SH2/SH3 rows ----

    @Test
    fun `not-a-cell markers cover the line or the next code line and a guarded-by marker three lines`() {
        assertEquals(emptyList(), sh2("a.clock++ // sync-hygiene-ignore: SH2 not-a-cell Foo"))
        assertEquals(emptyList(), sh2("// sync-hygiene-ignore: SH2 not-a-cell Foo\n\na.clock++"))
        assertEquals(emptyList(), sh2("// sync-hygiene-ignore: SH2 guarded-by lock\n\n\na.clock++"))
        assertEquals(listOf("UseTest.kt:5"), sh2("// sync-hygiene-ignore: SH2 guarded-by lock\n\n\n\na.clock++"))
        // a marker without a lock, in lower case, or with a lower case type is malformed and the hit stays
        for (marker in listOf("SH2 guarded-by", "sh2 guarded-by lock", "SH2 not-a-cell foo")) {
            val all: List<SyncHygieneViolation> = SyncHygieneScanner.scanModule(listOf(fake to cell, use to "x.clock++ // sync-hygiene-ignore: $marker"))
            assertEquals(listOf("SH-SUPPRESSION", "SH2"), all.map { it.rule }.sorted(), "marker: $marker")
        }
    }

    @Test
    fun `a trailing not-a-cell marker covers only its own statement`() {
        assertEquals(listOf("UseTest.kt:1"), sh2("x.clock++\nx.clock++ // sync-hygiene-ignore: SH2 not-a-cell Foo"))
        val two: List<SyncHygieneViolation> =
            SyncHygieneScanner.scanModule(listOf(fake to cell, use to "a.clock++ /* c */ ; b.clock++ // sync-hygiene-ignore: SH2 not-a-cell Foo"))
        assertEquals(listOf("SH-SUPPRESSION", "SH2"), two.map { it.rule }.sorted())
    }

    @Test
    fun `low-level-sync markers need a category a reason and the right distance`() {
        fun sh3(source: String): List<String> = hits("SH3", main to source)
        assertEquals(listOf("Main.kt:6"), sh3("fun f() {\n  // low-level-sync: hot-path - needed\n  synchronized(l) {}\n}\nfun g() {\n  synchronized(l) {}\n}"))
        assertEquals(listOf("Main.kt:5"), sh3("// low-level-sync: hot-path - needed\n\n\n\nsynchronized(l) {}"))
        assertEquals(emptyList(), sh3("synchronized(l) {} // low-level-sync: hot-path - needed"))
        assertEquals(listOf("Main.kt:2"), sh3("/** low-level-sync: hot-path - needed */\nsynchronized(l) {}"))
        assertEquals(listOf("Main.kt:1"), sh3("val s = \"// low-level-sync: hot-path - x\"; synchronized(l) {}"))
        assertEquals(listOf("Main.kt:2"), sh3("// see low-level-sync: hot-path - x\nsynchronized(l) {}"))
        for (marker in listOf("hot-path - ", "hot-path -x", "bogus - reason")) {
            val all: List<SyncHygieneViolation> = SyncHygieneScanner.scanModule(listOf(main to "// low-level-sync: $marker\nsynchronized(l) {}"))
            assertEquals(listOf("SH-SUPPRESSION", "SH3"), all.map { it.rule }.sorted(), "marker: $marker")
        }
    }

    // ---- SH3 vocabulary and counting ----

    @Test
    fun `primitives count once per occurrence and look-alikes do not count`() {
        fun sh3(source: String, file: String = main): List<String> = hits("SH3", file to source)
        assertEquals(listOf("Main.kt:1"), sh3("val l = java.util.concurrent.locks.ReentrantLock()"))
        assertEquals(listOf("Main.kt:1", "Main.kt:1"), sh3("val x: AtomicInteger = AtomicInteger()"))
        assertEquals(emptyList(), sh3("val r = synchronizedList(xs)\nval l = ReentrantLockStyle()\nval n = NSLocale()"))
        assertEquals(listOf("Main.kt:1"), sh3("kotlin.synchronized (lock) {}"))
        assertEquals(listOf("Main.kt:1"), sh3("val a = kotlin.concurrent.atomics.AtomicInt(0)"))
        assertEquals(listOf("Main.kt:1"), sh3("val a = AtomicIntArray(3)"))
        assertEquals(listOf("Main.kt:1"), sh3("val a = java.util.concurrent.atomic.AtomicLongFieldUpdater.newUpdater(A::class.java, \"x\")"))
        assertEquals(listOf("Main.kt:1"), sh3("val a = ReentrantReadWriteLock()"))
        assertEquals(listOf("Main.kt:1"), sh3("val s = java.util.concurrent.Semaphore(1)"))
        assertEquals(listOf("Main.kt:3"), sh3("import java.util.concurrent.Semaphore as Sem\n\nval s = Sem(1)"))
        assertEquals(emptyList(), sh3("val l = NSLock()", "iosTest/kotlin/p/A.kt"))
        assertEquals(listOf("A.kt:1"), sh3("val l = NSLock()", "iosMain/kotlin/p/A.kt"))
    }

    // ---- statements broken over lines: KDoc "(a line ending in `=`, `(` or `.`, or the next one starting with `.` / `?.`,
    //      up to four lines)" ----

    @Test
    fun `statements over two three and four lines are one hit on their first line`() {
        assertEquals(listOf("UseTest.kt:1"), sh2("a?.\n clock++"))
        assertEquals(listOf("UseTest.kt:1"), sh2("x.\n clock =\n x.clock + 1"))
        assertEquals(listOf("UseTest.kt:1"), sh2("x.\n clock =\n x.\n clock + 1"))
        assertEquals(emptyList(), sh2("val total = a.\n    clock"))
        assertEquals(emptyList(), sh2("foo(\n    a.clock\n    -1)"))
        assertEquals(listOf("UseTest.kt:1"), sh2("a.clock =\n // c\n a.clock + 1"))
    }

    @Test
    fun `named arguments and initialisers assign nothing but real statements still count`() {
        val head: String = "class Fake { var clock: Long by stateCell(0L)\n"
        assertEquals(emptyList(), hits("SH2", fake to "$head fun g() = copy(clock = clock + 1) }"))
        assertEquals(emptyList(), hits("SH2", fake to "$head fun g() = copy(count = 1,\n clock = clock + 1) }"))
        assertEquals(listOf("Fake.kt:2"), hits("SH2", fake to "$head fun g() { foo(); clock = clock + 1 } }"))
        assertEquals(listOf("Fake.kt:2"), hits("SH2", fake to "$head fun g() { when (x) { 1, 2 -> clock = clock + 1 } } }"))
        assertEquals(listOf("Fake.kt:2"), hits("SH2", fake to "$head fun g() { val z = fun() { clock = clock + 1 } } }"))
        assertEquals(listOf("Fake.kt:2"), hits("SH2", fake to "$head fun g() { x.also { clock = clock + 1 } } }"))
    }

    @Test
    fun `a plain local or parameter next to a cell is not a hit outside the declaring file`() {
        // the ruling's `fired` regression (case 11), here with a destructuring and a lambda parameter of the same name
        assertEquals(emptyList(), sh2("fun f() {\n  val (a, b) = p\n  val g = { clock: Int -> clock + 1 }\n}"))
        assertEquals(emptyList(), sh2("clock++\nval clock2 = 1", "var clock by stateCell(0)"))
    }

    @Test
    fun `a unicode named backtick cell is code like an ASCII one`() {
        // KDoc: the content of the backtick is a plain identifier (letters of any script), so it is code.
        val declaration: String = "class Fake { var `\u0441\u0447\u0451\u0442`: Long by stateCell(0L) }"
        assertEquals(listOf("UseTest.kt:1"), hits("SH2", fake to declaration, use to "a.`\u0441\u0447\u0451\u0442`++"))
    }

    @Test
    fun `a unicode escape character literal does not pair its quote with the next literal`() {
        // `'\u0041','}'`: each literal is blanked on its own, so the brace stays text and the template (and the RMW in it) goes on.
        assertEquals(listOf("UseTest.kt:1"), sh2("val s = \"\${ listOf('\\u0041','}') ; a.clock++ }\""))
    }

    @Test
    fun `a backtick left open on its line never pairs with one on a later line`() {
        // A backtick name cannot contain a line break, so the first backtick stays code and the code after the second one is seen.
        assertEquals(listOf("UseTest.kt:2"), sh2("val a = 1 `\na.clock++ `x y`"))
        assertEquals(listOf("UseTest.kt:3"), sh2("val a = 1 `\n`x y` ; val b = 2\na.clock++"))
    }

    @Test
    fun `a dollar run longer than the string prefix still ends in a template`() {
        // KDoc: in a `$$` string only `$${` is a template; an ordinary string is a one-dollar string, so `$${x}` is a dollar and a template.
        val dollar: String = "$"
        assertEquals(listOf("UseTest.kt:1"), sh2("val s = \"" + dollar + dollar + "{a.clock++}\""))
        assertEquals(listOf("UseTest.kt:1"), sh2("val s = " + dollar + dollar + "\"" + dollar + dollar + dollar + dollar + "{a.clock++}\""))
        assertEquals(emptyList(), sh2("val s = " + dollar + dollar + "\"" + dollar + "{a.clock++}\""))
        assertEquals(listOf("UseTest.kt:1"), sh2("val s = " + dollar + dollar + "\"" + dollar + dollar + "{a.clock++}\""))
    }
}
