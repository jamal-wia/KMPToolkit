package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit S round 1, attack 5 (task wiring): the check task run on a real module directory built by the test. Contract:
 * SyncHygieneCheckTask KDoc (scans every `.kt` under `src/<set>/kotlin` and `src/<set>/java`, compares with the baseline,
 * fails with one line per difference, writes the current counts as the report) and CONTRIBUTING.md (a malformed
 * suppression fails on its own; a count below its line fails until lowered).
 */
class SyncHygieneTaskAdvS1Test {

    private val root: File = Files.createTempDirectory("sync-hygiene-adv-s1").toFile()

    @AfterTest
    fun cleanup() {
        root.deleteRecursively()
    }

    private fun write(path: String, text: String) {
        File(root, path).apply { parentFile.mkdirs() }.writeText(text)
    }

    /** Builds module `m` under the temp root and returns the task action runner: the failure message or null. */
    private fun run(baseline: String): Pair<String?, File> {
        write("build-logic/sync-hygiene-baseline.txt", baseline)
        val rootProject: Project = ProjectBuilder.builder().withProjectDir(root).build()
        val module: Project = ProjectBuilder.builder().withName("m").withParent(rootProject)
            .withProjectDir(File(root, "m")).build()
        module.pluginManager.apply(SyncHygieneConventionPlugin::class.java)
        val task: SyncHygieneCheckTask = module.tasks.getByName("checkSyncHygiene") as SyncHygieneCheckTask
        // ProjectBuilder's rootDir is not the temp root, so the key prefix the plugin computes is not "m": pin it.
        task.modulePath.set("m")
        val message: String? = try {
            task.scan(); null
        } catch (e: GradleException) {
            e.message
        }
        return message to task.report.get().asFile
    }

    /** "every `.kt` under src/<set>/kotlin and src/<set>/java": both folders, any depth, any set name. */
    @Test
    fun `hits in kotlin and java folders of any source set are found and others are not`() {
        write("m/src/commonMain/kotlin/p/A.kt", "@Volatile var a = 0")
        write("m/src/main/java/p/B.kt", "@Volatile var b = 0")
        write("m/src/jvmShared/kotlin/C.kt", "@Volatile var c = 0")
        write("m/src/weirdSet/kotlin/deep/er/D.kt", "@Volatile var d = 0")
        write("m/src/commonMain/kotlin2/E.kt", "@Volatile var e = 0") // not a source folder: control for the negative side
        write("m/src/commonMain/resources/F.kt", "@Volatile var f = 0")
        val (message, report) = run("")
        assertTrue(message != null, "no failure for four real hits")
        val lines: List<String> = report.readLines().sorted()
        assertEquals(
            listOf(
                "m/src/commonMain/kotlin/p/A.kt:SH1:1",
                "m/src/jvmShared/kotlin/C.kt:SH1:1",
                "m/src/main/java/p/B.kt:SH1:1",
                "m/src/weirdSet/kotlin/deep/er/D.kt:SH1:1",
            ),
            lines,
        )
    }

    /** "a malformed one is itself a violation": the baseline never absorbs a malformed suppression. */
    @Test
    fun `a malformed suppression fails even when the baseline lists every other count`() {
        write("m/src/commonMain/kotlin/A.kt", "// low-level-sync: bogus - reason\nval l = ReentrantLock()")
        val (message, report) = run("m/src/commonMain/kotlin/A.kt:SH3:1\n")
        assertTrue(message != null && "SH-SUPPRESSION" in message, "message: $message")
        assertEquals(listOf("m/src/commonMain/kotlin/A.kt:SH3:1"), report.readLines())
    }

    /** "a count below its line fails until the line is lowered or removed". */
    @Test
    fun `an improved file fails until its baseline line is lowered`() {
        write("m/src/commonMain/kotlin/A.kt", "val x = 1")
        val (message, _) = run("m/src/commonMain/kotlin/A.kt:SH1:2\n")
        assertTrue(message != null && "improved" in message, "message: $message")
        write("m/src/commonMain/kotlin/A.kt", "@Volatile var a = 0")
        val (message2, _) = run("m/src/commonMain/kotlin/A.kt:SH1:2\n")
        assertTrue(message2 != null && "baseline says 2" in message2, "message: $message2")
    }

    /** "the task reads only its own slice": another module's lines, and a module whose path starts like ours, never count. */
    @Test
    fun `baseline lines of other modules are ignored`() {
        write("m/src/commonMain/kotlin/A.kt", "val x = 1")
        val (message, _) = run("m-extra/src/commonMain/kotlin/A.kt:SH1:3\nother/src/x/kotlin/B.kt:SH3:1\n")
        assertEquals(null, message)
    }

    /** "a malformed baseline line" is reported. Control: the same baseline without it passes. */
    @Test
    fun `malformed and repeated baseline lines fail`() {
        write("m/src/commonMain/kotlin/A.kt", "val x = 1")
        assertEquals(null, run("# comment\n\n").first)
        for (bad in listOf("m/src/A.kt:SH1:0", "m/src/A.kt:SH9:1", "m/A.kt:SH1:1", "m/src/A.kt:SH1:x", "m/src/A.kt:SH-SUPPRESSION:1")) {
            val message: String? = run("$bad\n").first
            assertTrue(message != null && "malformed" in message, "no failure for '$bad': $message")
        }
        val twice: String? = run("m/src/A.kt:SH1:1\nm/src/A.kt:SH1:2\n").first
        assertTrue(twice != null && "repeats" in twice, "message: $twice")
    }

    /** The control for every negative test above: a clean module passes and writes an empty report. */
    @Test
    fun `clean module passes with an empty report`() {
        write("m/src/commonMain/kotlin/A.kt", "val x = 1")
        val (message, report) = run("")
        assertEquals(null, message)
        assertEquals("", report.readText())
    }
}
