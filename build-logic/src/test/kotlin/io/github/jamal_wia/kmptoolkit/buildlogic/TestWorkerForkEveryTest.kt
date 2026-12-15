package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.Test as KotlinTest

/**
 * Requirements of `-PtestForkEvery` (plugin `kmptoolkit.testguard`): a worker JVM is replaced after N classes, 200 when
 * the property is not given, and `0` keeps one worker. The proof is the real thing: a fixture build runs real test
 * classes, each records the pid of the JVM it ran in, and the number of distinct pids is exact because classes run one
 * after another (`maxParallelForks` is 1) and Gradle starts the next worker after exactly N classes.
 */
class TestWorkerForkEveryTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    private val fixture: TestWorkerFixture by lazy { TestWorkerFixture(folder) }

    @KotlinTest
    fun `unset gives 200 and a number is taken as it is`() {
        assertEquals(200L, forkEveryOf(null))
        assertEquals(200L, DEFAULT_FORK_EVERY)
        assertEquals(0L, forkEveryOf("0"))
        assertEquals(7L, forkEveryOf(" 7 "))
    }

    @KotlinTest
    fun `a Robolectric task gets a shorter default and an explicit number still wins`() {
        assertEquals(25L, forkEveryOf(null, "testAndroidHostTest"))
        assertEquals(25L, DEFAULT_FORK_EVERY_ROBOLECTRIC)
        assertEquals(200L, forkEveryOf(null, "jvmTest"))
        assertEquals(200L, forkEveryOf(null, "test"))
        assertEquals(0L, forkEveryOf("0", "testAndroidHostTest"))
        assertEquals(7L, forkEveryOf("7", "testAndroidHostTest"))
    }

    @KotlinTest
    fun `a value that is not a count fails the build with the property named`() {
        listOf("abc", "-1", "", "1.5").forEach { bad: String ->
            val failure: GradleException = assertFailsWith<GradleException>("'$bad' must be refused") { forkEveryOf(bad) }
            assertTrue("testForkEvery" in failure.message.orEmpty(), failure.message)
        }
    }

    @KotlinTest
    fun `every Test task of the project gets the default, including one registered later`() {
        val project: Project = ProjectBuilder.builder().withProjectDir(folder.newFolder("plain")).build()
        project.pluginManager.apply("java")
        project.pluginManager.apply(TestWorkerGuardConventionPlugin::class.java)
        val late = project.tasks.register("jvmRealMediaTest", Test::class.java)

        assertEquals(200L, project.tasks.named("test", Test::class.java).get().forkEvery)
        assertEquals(200L, late.get().forkEvery)
    }

    @KotlinTest
    fun `a worker is replaced after N classes`() {
        val root: File = fixture.single(fixture.pidRecordingClasses(5))

        val result: BuildResult = fixture.run(root, "-PtestForkEvery=2")

        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome, result.output)
        val pids: Map<String, Long> = fixture.pidsOf(root)
        assertEquals(5, pids.size, "every class ran: $pids")
        // 5 classes, 2 per worker: workers of 2, 2 and 1 classes.
        assertEquals(3, pids.values.toSet().size, "workers: $pids")
        assertTrue(pids.values.toSet().none { it == ProcessHandle.current().pid() }, "tests run in a worker, not in the daemon")
        val byWorker: Map<Long, Int> = pids.values.groupingBy { it }.eachCount()
        assertEquals(listOf(1, 2, 2), byWorker.values.sorted(), "classes per worker: $byWorker")
    }

    @KotlinTest
    fun `zero keeps one worker for the whole task`() {
        val root: File = fixture.single(fixture.pidRecordingClasses(5))

        val result: BuildResult = fixture.run(root, "-PtestForkEvery=0")

        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome, result.output)
        assertEquals(1, fixture.pidsOf(root).values.toSet().size, "one worker: ${fixture.pidsOf(root)}")
    }

    @KotlinTest
    fun `the default keeps a few classes in one worker and a module that sets maxParallelForks to one is still replaced`() {
        val root: File = fixture.single(
            fixture.pidRecordingClasses(5),
            // What kmptoolkit-audio-player-javafx and others do in their own build file, after the convention plugin.
            extra = "test { maxParallelForks = 1 }\n",
        )

        fixture.run(root)
        assertEquals(1, fixture.pidsOf(root).values.toSet().size, "5 classes are far below the default of 200")

        File(root, "build/pids").deleteRecursively()
        fixture.run(root, "-PtestForkEvery=1", "--rerun-tasks")
        assertEquals(5, fixture.pidsOf(root).values.toSet().size, "forkEvery 1 with maxParallelForks 1: a worker per class")
    }
}
