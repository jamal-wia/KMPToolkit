package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Module-wide SH2 (ticket 7.0.0, group SYNC-8, plans/sync-hygiene-delegate-rmw-ruling.md section 2.4): a
 * read-modify-write on a `stateCell`-delegated, `@Volatile` or accessor-backed cell is found when it is used from
 * another file of the same module. Case numbers follow the ruling.
 */
class SyncHygieneScannerCrossFileTest {

    private val fakePath: String = "jvmTest/kotlin/p/Fake.kt"
    private val usePath: String = "commonTest/kotlin/p/UseTest.kt"
    private val otherPath: String = "commonTest/kotlin/p/OtherTest.kt"

    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun scan(vararg files: Pair<String, String>): List<SyncHygieneViolation> =
        SyncHygieneScanner.scanModule(files.toList())

    private fun sh2(vararg files: Pair<String, String>): List<String> =
        scan(*files).filter { it.rule == "SH2" }.map { "${it.file}:${it.line}" }

    private fun use(vararg lines: String): Pair<String, String> = usePath to lines.joinToString("\n")

    // ---- hits ----

    @Test
    fun `case 1 compound assignment on a stateCell name in another file`() {
        assertEquals(listOf("$usePath:1"), sh2(fakePath to cellFake, use("fake.clock += 5")))
    }

    @Test
    fun `case 2 every increment and compound form in another file`() {
        for (stmt in listOf("fake.clock++", "++fake.clock", "fake.clock--", "fake.clock -= 1", "fake.clock *= 2")) {
            assertEquals(listOf("$usePath:1"), sh2(fakePath to cellFake, use(stmt)), stmt)
        }
    }

    @Test
    fun `case 3 self-assignment through the same receiver in another file`() {
        assertEquals(listOf("$usePath:1"), sh2(fakePath to cellFake, use("fake.clock = fake.clock + 1")))
    }

    @Test
    fun `case 4 call and index receivers`() {
        assertEquals(listOf("$usePath:1"), sh2(fakePath to cellFake, use("fakes()[0].clock += 1")))
        assertEquals(listOf("$usePath:1"), sh2(fakePath to cellFake, use("newFake().clock++")))
    }

    private val accessorSource: String = listOf(
        "class Fake {",
        "    private val c = MutableStateFlow(0L)",
        "    var now: Long",
        "        get() = c.value",
        "        set(v) { c.value = v }",
        "    fun tick() { now += 1 }",
        "}",
    ).joinToString("\n")

    @Test
    fun `case 5 accessor form in the same file`() {
        assertEquals(listOf("$fakePath:6"), sh2(fakePath to accessorSource))
    }

    @Test
    fun `case 6 accessor form used in another file`() {
        assertEquals(
            listOf("$otherPath:1", "$fakePath:6"),
            sh2(fakePath to accessorSource, otherPath to "backend.now += 0L"),
        )
    }

    @Test
    fun `case 7 block getter and a getter over a derived value with a private setter`() {
        val block: String = listOf(
            "class A {",
            "    private val c = MutableStateFlow(0)",
            "    var n: Int",
            "        get() { return c.value }",
            "        set(v) { c.value = v }",
            "    fun f() { n++ }",
            "}",
        ).joinToString("\n")
        assertEquals(listOf("$fakePath:6"), sh2(fakePath to block))
        val derived: String = listOf(
            "class B {",
            "    private val calls = MutableStateFlow(listOf<String>())",
            "    var count: Int",
            "        get() = calls.value.size",
            "        private set(v) { }",
            "    fun f() { count++ }",
            "}",
        ).joinToString("\n")
        assertEquals(listOf("$fakePath:6"), sh2(fakePath to derived))
    }

    @Test
    fun `case 8 delegate on the next line`() {
        val fake: String = "class F {\n    var b: Map<String, Int>\n        by stateCell(emptyMap())\n}"
        assertEquals(listOf("$usePath:1"), sh2(fakePath to fake, use("f.b += \"a\" to 1")))
    }

    @Test
    fun `case 9 a Volatile name is in the shared registry`() {
        val a: String = "class A { @Volatile var n: Int = 0 }"
        val hits: List<SyncHygieneViolation> = scan("commonMain/kotlin/p/A.kt" to a, "commonMain/kotlin/p/B.kt" to "a.n++")
        assertEquals(listOf("commonMain/kotlin/p/B.kt:1"), hits.filter { it.rule == "SH2" }.map { "${it.file}:${it.line}" })
    }

    @Test
    fun `case 10 declared in one test set and used in another of the same module`() {
        assertEquals(listOf("$usePath:1"), sh2(fakePath to cellFake, use("fake.clock++")))
    }

    // ---- non-hits ----

    @Test
    fun `case 11 a bare local of the same name in another file`() {
        assertEquals(emptyList(), sh2(fakePath to cellFake, use("var clock = 0L", "clock++")))
    }

    @Test
    fun `case 12 a plain assignment across files`() {
        assertEquals(emptyList(), sh2(fakePath to cellFake, use("fake.clock = 7")))
    }

    @Test
    fun `case 13 this-qualified use in another file`() {
        assertEquals(emptyList(), sh2(fakePath to cellFake, use("class Z { var clock = 0L; fun f() { this.clock++ } }")))
    }

    @Test
    fun `case 14 longer names and names with a prefix`() {
        assertEquals(emptyList(), sh2(fakePath to cellFake, use("fake.clockSkew += 1", "fake.myclock++")))
    }

    @Test
    fun `case 15 comparison and read`() {
        assertEquals(emptyList(), sh2(fakePath to cellFake, use("val ok = fake.clock == fake.clock + 1", "val y = fake.clock + 1")))
    }

    @Test
    fun `case 16 names in comments strings raw strings and backtick names`() {
        val text: String = listOf(
            "// fake.clock += 1",
            "val s = \"fake.clock += 1\"",
            "val r = \"\"\"fake.clock++\"\"\"",
            "fun `fake.clock -= 1 works`() {}",
        ).joinToString("\n")
        assertEquals(emptyList(), sh2(fakePath to cellFake, usePath to text))
    }

    @Test
    fun `case 17 suppressed as not-a-cell above and on the same line`() {
        val above: String = "// sync-hygiene-ignore: SH2 not-a-cell OtherModel\nother.clock++"
        assertEquals(emptyList(), scan(fakePath to cellFake, use(above)).map { it.toString() })
        val same: String = "other.clock++ // sync-hygiene-ignore: SH2 not-a-cell OtherModel"
        assertEquals(emptyList(), scan(fakePath to cellFake, use(same)).map { it.toString() })
    }

    @Test
    fun `not-a-cell is also accepted in the declaring file`() {
        val text: String = "var clock: Long by stateCell(0L)\n// sync-hygiene-ignore: SH2 not-a-cell Local\nclock++"
        assertEquals(emptyList(), scan(fakePath to text).map { it.toString() })
    }

    @Test
    fun `case 18 suppressed with a lock`() {
        val above: String = "// sync-hygiene-ignore: SH2 guarded-by lock\nfake.clock += 1"
        assertEquals(emptyList(), scan(fakePath to cellFake, use(above)).map { it.toString() })
    }

    @Test
    fun `case 19 not-a-cell without a type is malformed and the hit stays`() {
        val text: String = "// sync-hygiene-ignore: SH2 not-a-cell\nfake.clock++"
        assertEquals(
            listOf("SH-SUPPRESSION", "SH2"),
            scan(fakePath to cellFake, use(text)).map { it.rule }.sorted(),
        )
    }

    @Test
    fun `case 20 an accessor over a backing field is not a cell`() {
        val text: String = "class X {\n    var x: Int\n        get() = field\n        set(v) { field = v }\n    fun f() { x++ }\n}"
        assertEquals(emptyList(), sh2(fakePath to text, otherPath to "o.x++"))
    }

    @Test
    fun `case 21 a val accessor is not registered`() {
        val text: String = "class X {\n    private val c = MutableStateFlow(0L)\n    val now: Long\n        get() = c.value\n}"
        assertEquals(emptyList(), sh2(fakePath to text, otherPath to "x.now++"))
    }

    @Test
    fun `case 22 modules are isolated`() {
        assertEquals(emptyList(), sh2(fakePath to cellFake))
        assertEquals(emptyList(), sh2(usePath to "fake.clock++"))
    }

    @Test
    fun `a plain var followed by a val accessor is not an accessor`() {
        val text: String = "class X {\n    var plain: Int = 0\n    val now: Long\n        get() = c.value\n}"
        assertEquals(emptyList(), sh2(fakePath to text, otherPath to "x.plain++"))
    }

    // ---- review round 1 (findings 1-6), ported from the reviewer's probes ----

    private val twoCells: Pair<String, String> =
        fakePath to "class Fake { var clock: Long by stateCell(0L)\n var count: Int by stateCell(0) }"

    private fun hits(text: String, fake: Pair<String, String> = twoCells): Int = sh2(fake, use(text)).size

    @Test
    fun `finding 1 receivers ending in not-null assertion or a lambda block`() {
        assertEquals(1, hits("fake!!.clock += 1"))
        assertEquals(1, hits("fake!!.clock++"))
        assertEquals(1, hits("++fake!!.clock"))
        assertEquals(1, hits("run { fake }.clock += 1"))
    }

    @Test
    fun `finding 2 self-assignment through a whole receiver chain`() {
        assertEquals(1, hits("rig.fake.clock = rig.fake.clock + 1"))
        assertEquals(1, hits("this.fake.clock = this.fake.clock + 1"))
        assertEquals(1, hits("fakes[0].clock = fakes[0].clock + 1"))
        assertEquals(1, hits("f().clock = f().clock + 1"))
        assertEquals(1, hits("fake!!.clock = fake!!.clock - 1"))
        // different receivers are not a self-assignment
        assertEquals(0, hits("a.clock = b.clock + 1"))
    }

    @Test
    fun `finding 3 a declaring file gets the qualified forms too`() {
        assertEquals(
            1,
            sh2(fakePath to "class Fake { var clock: Long by stateCell(0L) }\nfun bump(f: Fake) { f.clock = f.clock + 1 }").size,
        )
        assertEquals(
            1,
            sh2(twoCells, use("class Local { var clock: Long by stateCell(0L) }\nfun t(shared: Fake) { shared.clock = shared.clock + 1 }")).size,
        )
    }

    private fun accessor(vararg body: String): Pair<String, String> =
        fakePath to (listOf("class A {", "    private val c = MutableStateFlow(0L)", "    var now: Long") +
            body.map { "        $it" } + "}").joinToString("\n")

    @Test
    fun `finding 4 accessor getters with a declared type or parentheses, and a setter written first`() {
        assertEquals(1, sh2(accessor("get(): Long = c.value", "set(v) { c.value = v }"), otherPath to "a.now += 1").size)
        assertEquals(1, sh2(accessor("get() = (c.value)", "set(v) { c.value = v }"), otherPath to "a.now += 1").size)
        assertEquals(1, sh2(accessor("get(): Long { return c.value }", "set(v) { c.value = v }"), otherPath to "a.now += 1").size)
        assertEquals(1, sh2(accessor("set(v) { val t = v; c.value = t }", "get() = c.value"), otherPath to "a.now += 1").size)
    }

    @Test
    fun `finding 5 not-a-cell covers only its own line or the next code line`() {
        // a marker for one receiver does not hide a real cell three lines below
        val text: String = "// sync-hygiene-ignore: SH2 not-a-cell OtherModel\nother.clock++\nprintln()\nfake.count += 1"
        assertEquals(listOf("$usePath:4"), sh2(twoCells, use(text)))
        // not the line after the next either
        val far: String = "// sync-hygiene-ignore: SH2 not-a-cell OtherModel\nprintln()\nfake.count += 1"
        assertEquals(listOf("$usePath:3"), sh2(twoCells, use(far)))
        // a trailing marker covers its own line only
        val trailing: String = "other.clock++ // sync-hygiene-ignore: SH2 not-a-cell OtherModel\nfake.count += 1"
        assertEquals(listOf("$usePath:2"), sh2(twoCells, use(trailing)))
    }

    @Test
    fun `finding 5 the type of a not-a-cell marker must be a type name`() {
        val rules: List<String> = scan(twoCells, use("// sync-hygiene-ignore: SH2 not-a-cell -\nfake.clock += 1")).map { it.rule }.sorted()
        assertEquals(listOf("SH-SUPPRESSION", "SH2"), rules)
        val lower: List<String> = scan(twoCells, use("// sync-hygiene-ignore: SH2 not-a-cell other\nfake.clock += 1")).map { it.rule }.sorted()
        assertEquals(listOf("SH-SUPPRESSION", "SH2"), lower)
    }

    @Test
    fun `finding 5 a stale not-a-cell marker is reported`() {
        val stale: List<SyncHygieneViolation> =
            scan(twoCells, use("// sync-hygiene-ignore: SH2 not-a-cell Nothing\nprintln()"))
        assertEquals(listOf("SH-SUPPRESSION"), stale.map { it.rule })
        assertEquals(1, stale.single().line)
    }

    @Test
    fun `finding 6 parenthesised, two-line and newline-chained read-modify-write`() {
        assertEquals(1, hits("fake.clock = (fake.clock + 1)"))
        assertEquals(1, hits("fake.clock =\n    fake.clock + 1"))
        assertEquals(1, hits("fake\n    .clock += 1"))
        assertEquals(1, hits("fake .clock += 1"))
        assertEquals(1, hits("this@Outer.clock++"))
        assertEquals(2, hits("fake.clock /= 2\nfake.clock %= 3"))
        assertEquals(1, hits("fake.also { it.clock++ }"))
        assertEquals(1, hits("val f = fake\nf.clock += 1"))
        // the two-line form is one hit, not two, and a plain assignment followed by an unrelated line is none
        assertEquals(0, hits("fake.clock =\n    5"))
    }

    // ---- the task passes the whole module to one scan ----

    @Test
    fun `the check task fails on a cross-file read-modify-write in one module`() {
        val root: File = Files.createTempDirectory("sh2x").toFile()
        try {
            File(root, "build-logic").mkdirs()
            File(root, "build-logic/sync-hygiene-baseline.txt").writeText("")
            val dir: File = File(root, "src/commonTest/kotlin/p").apply { mkdirs() }
            File(dir, "Fake.kt").writeText(cellFake)
            File(dir, "UseTest.kt").writeText("fun t(fake: Fake) { fake.clock += 5 }")
            val project: Project = ProjectBuilder.builder().withProjectDir(root).build()
            project.pluginManager.apply(SyncHygieneConventionPlugin::class.java)
            val task = project.tasks.getByName("checkSyncHygiene") as SyncHygieneCheckTask
            val failure: GradleException = assertFailsWith<GradleException> { task.scan() }
            assertTrue("UseTest.kt" in failure.message.orEmpty() && "SH2" in failure.message.orEmpty(), failure.message)
        } finally {
            root.deleteRecursively()
        }
    }
}
