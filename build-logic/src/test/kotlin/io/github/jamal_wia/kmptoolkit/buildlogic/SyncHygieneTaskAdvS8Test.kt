package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/**
 * Unit S round 8: the check task on odd source trees. Contract: SyncHygieneCheckTask KDoc (scans every `.kt` file under
 * the module's source folders; fails with one line per difference; the report holds the current counts). An odd tree
 * either has its hits counted or fails the task; it never passes silently.
 */
class SyncHygieneTaskAdvS8Test {

    private val root: File = Files.createTempDirectory("sync-hygiene-adv-s8").toFile()
    private val outside: File = Files.createTempDirectory("sync-hygiene-adv-s8-out").toFile()

    @AfterTest
    fun cleanup() {
        // Links are removed as links first, so that nothing is deleted through them.
        root.walkBottomUp().onEnter { !Files.isSymbolicLink(it.toPath()) }.forEach { it.delete() }
        root.deleteRecursively()
        outside.deleteRecursively()
    }

    private fun file(base: File, path: String): File = File(base, path).apply { parentFile.mkdirs() }

    private fun link(path: String, target: File) {
        Files.createSymbolicLink(file(root, path).toPath(), target.toPath())
    }

    private fun run(baseline: String = ""): Pair<String?, List<String>> {
        file(root, "build-logic/sync-hygiene-baseline.txt").writeText(baseline)
        val rootProject: Project = ProjectBuilder.builder().withProjectDir(root).build()
        val module: Project = ProjectBuilder.builder().withName("m").withParent(rootProject)
            .withProjectDir(File(root, "m").apply { mkdirs() }).build()
        module.pluginManager.apply(SyncHygieneConventionPlugin::class.java)
        val task: SyncHygieneCheckTask = module.tasks.getByName("checkSyncHygiene") as SyncHygieneCheckTask
        task.modulePath.set("m")
        val message: String? = try {
            task.scan(); null
        } catch (e: GradleException) {
            e.message
        }
        return message to task.report.get().asFile.readLines()
    }

    @Test
    fun `hits behind a linked folder and a linked file are counted`() {
        file(outside, "dir/A.kt").writeText("@Volatile var a = 0")
        file(outside, "B.kt").writeText("@Volatile var b = 0")
        link("m/src/commonMain/kotlin/linked", File(outside, "dir"))
        link("m/src/commonMain/kotlin/B.kt", File(outside, "B.kt"))
        val (message, report) = run()
        assertTrue(message != null, "passed with two hits behind links")
        assertEquals(
            listOf("m/src/commonMain/kotlin/B.kt:SH1:1", "m/src/commonMain/kotlin/linked/A.kt:SH1:1"),
            report,
        )
    }

    @Test
    fun `a dangling source link fails the task`() {
        link("m/src/commonMain/kotlin/Gone.kt", File(outside, "no-such-file.kt"))
        assertFails { run() }
    }

    @Test
    fun `bytes that are not UTF-8 do not hide a hit`() {
        file(root, "m/src/commonMain/kotlin/A.kt").writeBytes(
            "// café\n@Volatile var a = 0\nval s = \"ÿþ\"\n".toByteArray(Charsets.ISO_8859_1),
        )
        val (message, report) = run()
        assertTrue(message != null)
        assertEquals(listOf("m/src/commonMain/kotlin/A.kt:SH1:1"), report)
    }

    @Test
    fun `empty files and a folder named like a source file pass and are no hit`() {
        file(root, "m/src/commonMain/kotlin/Empty.kt").writeText("")
        file(root, "m/src/commonMain/kotlin/Bom.kt").writeText("﻿")
        file(root, "m/src/commonMain/kotlin/Dir.kt/inner.txt").writeText("@Volatile var a = 0")
        val (message, report) = run()
        assertEquals(null, message)
        assertEquals(emptyList(), report)
    }

    @Test
    fun `a module without sources fails on a baseline line it no longer matches`() {
        val (message, report) = run("m/src/commonMain/kotlin/A.kt:SH1:1\n")
        assertTrue(message != null && "improved" in message, "message: $message")
        assertEquals(emptyList(), report)
    }

    @Test
    fun `a baseline with a byte order mark before a line fails clearly`() {
        file(root, "m/src/commonMain/kotlin/A.kt").writeText("val x = 1")
        val (message, _) = run("﻿# header\n")
        assertTrue(message != null && "malformed" in message, "message: $message")
    }
}
