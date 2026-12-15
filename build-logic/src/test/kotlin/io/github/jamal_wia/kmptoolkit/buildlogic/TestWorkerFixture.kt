package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A small Gradle build that applies the real `kmptoolkit.testguard` plugin (from the plugin-under-test classpath of
 * this module) to a Java project holding real JUnit tests, so the guard is checked on the real thing and not on a
 * model of it. The JUnit jars are those of this test's own class path, so the fixture needs no network.
 */
internal class TestWorkerFixture(private val folder: TemporaryFolder) {

    private fun jarOf(type: Class<*>): String =
        File(type.protectionDomain.codeSource.location.toURI()).absolutePath.replace('\\', '/')

    /** The JUnit and Hamcrest jars as the fixture's `testImplementation`. */
    private val testJars: String = "'${jarOf(org.junit.Test::class.java)}', '${jarOf(org.hamcrest.Matcher::class.java)}'"

    /** TestKit's own Gradle user home: nothing is written into the developer's `~/.gradle`. */
    private val testKitDir: File = File(checkNotNull(System.getProperty("kmptoolkit.testKitDir")))

    private fun projectBuildScript(extra: String = ""): String = """
        plugins {
            id 'java-library'
            id 'kmptoolkit.testguard'
        }
        dependencies { testImplementation files($testJars) }
        test {
            useJUnit()
            if (project.hasProperty('heap')) maxHeapSize = project.property('heap')
        }
        $extra
    """.trimIndent() + "\n"

    /** One project with the given test classes: `name` to the body of the class (its `@Test` methods and helpers). */
    fun single(tests: Map<String, String>, extra: String = ""): File {
        val root: File = folder.newFolder("fixture")
        File(root, "settings.gradle").writeText("rootProject.name = 'fixture'\n")
        File(root, "build.gradle").writeText(projectBuildScript(extra))
        tests.forEach { (name: String, body: String) -> writeClass(File(root, "src/test/java"), name, body) }
        return root
    }

    /** `count` classes, each with one passing test that records the pid of the JVM it ran in under `build/pids`. */
    fun pidRecordingClasses(count: Int): Map<String, String> = (1..count).associate { index: Int ->
        "Pid${index}Test" to """
            @Test public void recordsItsWorker() throws Exception {
                java.io.File dir = new java.io.File("build/pids");
                dir.mkdirs();
                java.nio.file.Files.write(
                    new java.io.File(dir, "Pid${index}Test.txt").toPath(),
                    String.valueOf(ProcessHandle.current().pid()).getBytes());
            }
        """.trimIndent()
    }

    fun writeClass(sourceRoot: File, name: String, body: String) {
        val file = File(sourceRoot, "$name.java")
        file.parentFile.mkdirs()
        file.writeText("import org.junit.Test;\npublic class $name {\n$body\n}\n")
    }

    /** The distinct worker JVMs that [pidRecordingClasses] saw in [root], by class. */
    fun pidsOf(root: File): Map<String, Long> = File(root, "build/pids").listFiles().orEmpty()
        .associate { it.nameWithoutExtension to it.readText().trim().toLong() }

    fun run(root: File, vararg args: String, expectFailure: Boolean = false): BuildResult {
        val runner: GradleRunner = GradleRunner.create()
            .withProjectDir(root)
            .withTestKitDir(testKitDir)
            .withPluginClasspath()
            .withArguments("test", "--console=plain", "--no-build-cache", "-PtestHangCheckSeconds=1", *args)
        return if (expectFailure) runner.buildAndFail() else runner.build()
    }

    /** Two projects `hangs` and `works` that both apply the plugin; `works` has four 3 s tests that outlast a 5 s kill. */
    fun twoProjects(hangsSources: Map<String, String>): BuildResult {
        val root: File = folder.newFolder("two-projects")
        File(root, "settings.gradle").writeText("rootProject.name = 'fixture'\ninclude 'hangs', 'works'\n")
        File(root, "build.gradle").writeText("")
        listOf("hangs", "works").forEach { name: String ->
            File(root, name).mkdirs()
            File(root, "$name/build.gradle").writeText(projectBuildScript())
        }
        hangsSources.forEach { (name: String, body: String) -> writeClass(File(root, "hangs/src/test/java"), name, body) }
        // Four tests of 3 s each: under the 5 s limit one by one, but still running when the other project is killed.
        writeClass(
            File(root, "works/src/test/java"),
            "WorksTest",
            (1..4).joinToString("\n") { "@Test public void t$it() throws Exception { Thread.sleep(3_000L); }" },
        )
        return GradleRunner.create()
            .withProjectDir(root)
            .withTestKitDir(testKitDir)
            .withPluginClasspath()
            .withArguments(
                "test", "--continue", "--parallel", "--console=plain", "--no-build-cache",
                "-PtestHangCheckSeconds=1", "-PtestHangLimitSeconds=5",
            )
            .buildAndFail()
    }
}
