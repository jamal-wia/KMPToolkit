package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 6 (rule-model adversary + contract-lawyer) tests that pass on the scanner: the sentences of the KDoc and of CONTRIBUTING
 * SH1-SH3 about WHAT a rule means, attacked from the semantic side (receiver shapes, marker reach, source-set classes, names that
 * assign nothing, accessor order). Every input is legal on kotlinc 2.4.21; each test carries a control twin on the same input
 * with the cell or the primitive taken away, or with the marker moved out of reach.
 */
class SyncHygieneScannerAdvS6Test {
    private fun sh2(vararg files: Pair<String, String>): List<Pair<String, Int>> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == "SH2" }.map { it.file.substringAfterLast('/') to it.line }

    private fun rules(path: String, text: String): List<Pair<String, Int>> =
        SyncHygieneScanner.scan(path, text).map { it.rule to it.line }

    private val main = "commonMain/kotlin/p/F.kt"

    /**
     * KDoc: in a file that does not declare the name only the qualified form counts, "any receiver chain: `a.b`, `f()`, `xs[0]`,
     * `a!!`, `(a as B)`, `run { a }`". Statements of expression shapes the earlier rounds did not use as a receiver.
     */
    @Test
    fun `an unusual receiver expression in another file is a hit and the same text without a cell is not`() {
        val statements: List<String> = listOf(
            "try { a } catch (e: Exception) { b }.c++",
            "(if (x) a else b).c++",
            "run lit@{ a }.c++",
            "n?.let { it }!!.c++",
            "(when { x -> a else -> b }).c += 2",
            "(n ?: a).c--",
            "listOf(a)[0].c++",
            "val s = \"\${a.c++}\"",
            "a.also { it.c *= 2 }",
            "(((a.c))) += 1",
            "a /* x */ . /* y */ c ++",
            "listOf<Foo>(a).first().c++",
            "a.let<Foo, Foo> { it }.c++",
        )
        for (statement in statements) {
            val user = "commonMain/kotlin/p/B.kt" to "fun f(a: Foo, b: Foo, x: Boolean, n: Foo?) {\n$statement\n}\n"
            assertEquals(listOf("B.kt" to 2), sh2("commonMain/kotlin/p/Foo.kt" to "class Foo { @Volatile var c = 0 }\n", user), statement)
            assertEquals(emptyList(), sh2("commonMain/kotlin/p/Foo.kt" to "class Foo { var c = 0 }\n", user), "control: no cell: $statement")
        }
    }

    /** CONTRIBUTING: "`// low-level-sync: ...` on the same line or within the three lines above": three lines below the marker is covered, four is not. */
    @Test
    fun `the reach of a low-level-sync marker is exactly three lines below it`() {
        val marker = "// low-level-sync: hot-path - measured\n"
        assertEquals(emptyList(), rules(main, marker + "\n\nval a = synchronized(Any()) { 1 }\n"))
        assertEquals(listOf("SH3" to 5), rules(main, marker + "\n\n\nval a = synchronized(Any()) { 1 }\n"))
        assertEquals(emptyList(), rules(main, marker + "\n\n@Volatile var v = 0\n"))
        assertEquals(listOf("SH1" to 5), rules(main, marker + "\n\n\n@Volatile var v = 0\n"))
        assertEquals(listOf("SH3" to 1), rules(main, "val a = synchronized(Any()) { 1 }\n" + marker), "a marker below the hit covers nothing")
    }

    /** CONTRIBUTING: `not-a-cell` "covers only its own line or the next code line; a marker that covers no hit fails as stale". */
    @Test
    fun `a not-a-cell marker covers one statement and a stale one is reported`() {
        val foo = "commonMain/kotlin/p/Foo.kt" to "class Foo { @Volatile var c = 0 }\n"
        val marker = "// sync-hygiene-ignore: SH2 not-a-cell Bar\n"
        fun user(text: String): Pair<String, String> = "commonMain/kotlin/p/B.kt" to "fun f(o: Foo) {\n$text}\n"
        assertEquals(listOf("B.kt" to 4), sh2(foo, user(marker + "  o.c++\n  o.c++\n")), "the line below the covered one stays a hit")
        assertEquals(listOf("B.kt" to 3), sh2(foo, user("  o.c++ // sync-hygiene-ignore: SH2 not-a-cell Bar\n  o.c++\n")), "a trailing marker covers its own line only")
        assertEquals(listOf("B.kt" to 2, "B.kt" to 3), sh2(foo, user("  o.c++\n  o.c++\n")), "control: no marker")
        val stale: List<Pair<String, Int>> = SyncHygieneScanner.scanModule(listOf(foo, user(marker + "  val x = 1\n")))
            .filter { it.rule != "SH1" }.map { it.rule to it.line }
        assertEquals(listOf("SH-SUPPRESSION" to 2), stale)
    }

    /**
     * KDoc: "A named argument (`copy(count = count + 1)`) and an initialiser (`val count = count + 1`) assign nothing"; the parameter
     * `c` of a method is not the property `c`, and a qualified write of the parameter reads another name.
     */
    @Test
    fun `a named argument in a call, with a trailing comma or a line break, assigns nothing`() {
        val text = "class A {\n  @Volatile var c = 0\n  fun copyWith(c: Int): Int = c\n  fun g(c: Int): Int = copyWith(c = c + 1)\n" +
            "  fun h(c: Int): Int = copyWith(\n      c = c + 1,\n  )\n  fun k(c: Int): A { val r = A(); r.c = c + 1; return r }\n}\n"
        assertEquals(emptyList(), sh2("commonMain/kotlin/p/A.kt" to text))
        val real = "class A {\n  @Volatile var c = 0\n  fun f() {\n    c = c + 1\n  }\n}\n"
        assertEquals(listOf("A.kt" to 4), sh2("commonMain/kotlin/p/A.kt" to real), "control: a real self-assignment")
    }

    /** KDoc: "a set is a TEST set when its folder name is `test` or ends in `Test`"; SH3 is for non-test sets, SH1 for every set. */
    @Test
    fun `source set classification follows the folder name only`() {
        val lock = "val l = ReentrantLock()\n"
        for (set in listOf("commonMain", "jvmMain", "jvmShared", "testFixtures", "main", "iosMain", "androidMain")) {
            assertEquals(listOf("SH3" to 1), rules("$set/kotlin/p/F.kt", lock), set)
        }
        for (set in listOf("commonTest", "test", "androidInstrumentedTest", "androidHostTest", "uiTest", "iosSimulatorArm64Test", "jvmSharedTest")) {
            assertEquals(emptyList(), rules("$set/kotlin/p/F.kt", lock), set)
            assertEquals(listOf("SH1" to 1), rules("$set/kotlin/p/F.kt", "@Volatile var v = 0\n"), "SH1 counts in every set: $set")
        }
    }

    /** KDoc: "in a file that does not declare the name only the qualified form `receiver.name` counts, never a bare name or `this.name`". */
    @Test
    fun `outside the declaring file the bare name and this-name are not hits and the qualified name is`() {
        val foo = "commonMain/kotlin/p/Foo.kt" to "class Foo { @Volatile var c = 0 }\n"
        fun user(statement: String): Pair<String, String> = "commonMain/kotlin/p/B.kt" to "class B(val o: Foo) {\n  var c = 0\n  fun f() {\n    $statement\n  }\n}\n"
        assertEquals(emptyList(), sh2(foo, user("c++")))
        assertEquals(emptyList(), sh2(foo, user("this.c++")))
        assertEquals(listOf("B.kt" to 4), sh2(foo, user("o.c++")))
    }

    /** KDoc: the accessor form's getter "lies within three lines of the `var`"; the setter may come first. */
    @Test
    fun `an accessor whose setter comes before its getter is a cell and a getter without a cell is not`() {
        fun text(getter: String): String =
            "class A {\n  private val a = MutableStateFlow(0L)\n  var clock: Long\n    set(v) { a.value = v }\n    $getter\n  fun f() { clock++ }\n}\n"
        assertEquals(listOf("A.kt" to 6), sh2("commonMain/kotlin/p/A.kt" to text("get() = a.value")))
        assertEquals(emptyList(), sh2("commonMain/kotlin/p/A.kt" to text("get() = 3L")))
    }

    /** KDoc: the accessor's getter lies "within three lines of the `var` and before the next declaration": a member function named `get` is no getter. */
    @Test
    fun `a function named get after a plain var is not the getter of the var`() {
        fun text(second: String): String =
            "class A {\n  private val a = MutableStateFlow(0L)\n  var plain = 0L\n  $second\n  fun f() { plain++ }\n}\n"
        assertEquals(emptyList(), sh2("commonMain/kotlin/p/A.kt" to text("fun get() = a.value")))
        assertEquals(listOf("A.kt" to 5), sh2("commonMain/kotlin/p/A.kt" to text("get() = a.value")), "control: a real getter")
    }

    /** KDoc: only "a receiver chain of more than 128 segments" is not seen in the self-assignment form, so 128 segments are seen. */
    @Test
    fun `a self-assignment through a receiver of 128 segments is a hit`() {
        val receiver: String = List(128) { "a" }.joinToString(".")
        val foo = "commonMain/kotlin/p/Foo.kt" to "class Foo { @Volatile var c = 0 }\n"
        assertEquals(listOf("B.kt" to 1), sh2(foo, "commonMain/kotlin/p/B.kt" to "fun f() { $receiver.c = $receiver.c + 1 }\n"))
        assertEquals(emptyList(), sh2(foo, "commonMain/kotlin/p/B.kt" to "fun f() { $receiver.c = $receiver.d + 1 }\n"), "control: another name")
    }

    /** KDoc: "`import` and `package` headers (up to `;` or the line end) are skipped": a package segment is no primitive. */
    @Test
    fun `a package header that holds a primitive name is no hit`() {
        assertEquals(emptyList(), rules(main, "package demo.CountDownLatch\n\nval a = 1\n"))
        assertEquals(listOf("SH3" to 3), rules(main, "package demo.latches\n\nval a = CountDownLatch(1)\n"), "control: the same name in code")
    }
}
