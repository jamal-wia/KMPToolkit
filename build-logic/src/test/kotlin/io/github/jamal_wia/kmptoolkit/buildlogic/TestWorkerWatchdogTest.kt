package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Requirements of the hang and memory watchdog of `kmptoolkit.testguard`, checked on small fixture builds that hold real
 * JUnit tests and apply the real plugin:
 * - a test that never ends fails the build in about the limit, the output names the test and the thread dump of the
 *   worker is on disk and shows the hung test: the build does not wait for the test;
 * - a test that blocks in a way `Thread.interrupt` cannot reach is ended too, because the worker process is killed;
 * - tests inside the limit pass, and a slow one is reported as SLOW without failing the build;
 * - a worker whose heap is full is ended as OUT OF MEMORY long before the hang limit, the class that filled it is
 *   named and a class histogram is on disk: the test that is merely slowed by it is not called hung;
 * - a worker that ends close to its limit passes with a TEST MEMORY warning that names the class, one that frees
 *   what it used passes without, and both leave summary.txt;
 * - a hang is ended only in its own project, also when no frame of the dump names the test class.
 *
 * What decides each verdict is a function of numbers and is checked exactly in [TestWorkerMemoryTest]; here the
 * only timing is a bound that a wrong guard would blow by minutes (the hung test sleeps for an hour, the full-heap
 * test runs for two minutes unless it is ended).
 */
class TestWorkerWatchdogTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    private val fixture: TestWorkerFixture by lazy { TestWorkerFixture(folder) }

    /** `keep(megabytes)` holds that much in a static list for the rest of the worker's life; `churn` makes garbage. */
    private val memoryHelpers: String = """
        static final java.util.List<byte[]> KEPT = new java.util.ArrayList<>();
        static volatile byte[] sink;
        static void keep(int megabytes) { for (int i = 0; i < megabytes * 4; i++) KEPT.add(new byte[256 * 1024]); }
        static void churn(int megabytes) { for (int i = 0; i < megabytes * 16; i++) sink = new byte[64 * 1024]; }
    """.trimIndent()

    private fun secondsOf(block: () -> BuildResult): Pair<BuildResult, Long> {
        // timing-free verdicts: this only bounds how long a wrong guard could have waited
        val began: Long = System.nanoTime()
        val result: BuildResult = block()
        return result to (System.nanoTime() - began) / 1_000_000_000L
    }

    @Test
    fun `a test that never ends fails the build in about the limit and is named`() {
        val root: File = fixture.single(
            mapOf(
                "HangingTest" to """
                    @Test public void passes() {}
                    @Test public void hangs() throws Exception { Thread.sleep(3_600_000L); }
                """.trimIndent(),
            ),
        )

        val (result: BuildResult, seconds: Long) = secondsOf { fixture.run(root, "-PtestHangLimitSeconds=5", expectFailure = true) }

        assertEquals(TaskOutcome.FAILED, result.task(":test")?.outcome)
        assertTrue("HUNG TEST: HangingTest.hangs" in result.output, "the hung test must be named:\n${result.output}")
        assertTrue(seconds < 120, "the build must end near the limit, not wait for the test: took ${seconds}s")
        val dumps: List<File> = File(root, "build/test-hang").listFiles().orEmpty().toList()
        assertTrue(dumps.isNotEmpty(), "a thread dump must be saved")
        assertTrue(dumps.any { "HangingTest" in it.readText() }, "a dump must show the hung test's thread")
    }

    @Test
    fun `a thread that swallows interrupts is ended too`() {
        val root: File = fixture.single(
            mapOf(
                "StubbornTest" to """
                    @Test public void ignoresInterrupts() {
                        while (true) {
                            try { Thread.sleep(1_000L); } catch (InterruptedException ignored) { }
                        }
                    }
                """.trimIndent(),
            ),
        )

        val (result: BuildResult, seconds: Long) = secondsOf { fixture.run(root, "-PtestHangLimitSeconds=5", expectFailure = true) }

        assertEquals(TaskOutcome.FAILED, result.task(":test")?.outcome)
        assertTrue("HUNG TEST: StubbornTest.ignoresInterrupts" in result.output, result.output)
        assertTrue(seconds < 120, "took ${seconds}s")
    }

    @Test
    fun `tests inside the limit pass and a slow one is reported but not failed`() {
        val root: File = fixture.single(
            mapOf(
                "FineTest" to """
                    @Test public void quick() {}
                    @Test public void slowButFine() throws Exception { Thread.sleep(2_500L); }
                """.trimIndent(),
            ),
        )

        val result: BuildResult = fixture.run(root, "-PtestHangLimitSeconds=60", "-PtestSlowLimitSeconds=1")

        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome)
        assertTrue("SLOW TEST: FineTest.slowButFine" in result.output, result.output)
        assertTrue("HUNG TEST" !in result.output, result.output)
    }

    @Test
    fun `a worker with a full heap is ended as out of memory and the class that filled it is named`() {
        val root: File = fixture.single(
            mapOf(
                "FullHeapTest" to memoryHelpers + "\n" + """
                    @Test public void fillsTheHeapAndGoesOn() {
                        // Everything the heap can hold, less a few megabytes to go on running in.
                        try { while (true) KEPT.add(new byte[256 * 1024]); } catch (OutOfMemoryError full) { }
                        for (int i = 0; i < 12; i++) KEPT.remove(KEPT.size() - 1);
                        long end = System.nanoTime() + 120_000_000_000L;
                        while (System.nanoTime() < end) {
                            try { sink = new byte[32 * 1024]; } catch (OutOfMemoryError stillFull) { }
                        }
                    }
                """.trimIndent(),
            ),
        )

        val (result: BuildResult, seconds: Long) = secondsOf {
            fixture.run(
                root, "-Pheap=64m", "-PtestMemoryWindowSeconds=5", "-PtestHangLimitSeconds=900", expectFailure = true,
            )
        }
        val output: String = result.output

        assertEquals(TaskOutcome.FAILED, result.task(":test")?.outcome)
        assertTrue("TEST WORKER OUT OF MEMORY" in output, "the full worker must be named as such:\n$output")
        assertTrue("HUNG TEST" !in output, "a slowed test is not a hung one:\n$output")
        assertTrue(
            Regex("""Memory stayed in use after:\s+\d+ MB {2}FullHeapTest""").containsMatchIn(output),
            "the class that filled the heap must be named:\n$output",
        )
        assertTrue(seconds < 240, "the build must end when the heap is full, not at the hang limit: took ${seconds}s")
        val histograms: List<File> = File(root, "build/test-memory/test").listFiles().orEmpty()
            .filter { it.name.startsWith("histogram-pid") }
        assertTrue(histograms.any { "[B" in it.readText() }, "a class histogram showing the byte arrays must be saved")
    }

    @Test
    fun `a worker that ends close to its limit passes with a warning that names the class`() {
        val root: File = fixture.single(
            mapOf(
                "KeepsTest" to memoryHelpers + "\n" + """
                    @Test public void keepsMostOfTheHeap() { keep(72); churn(600); }
                """.trimIndent(),
            ),
        )

        // 72 of 128 MB with the warning at 50%: a heap this small refuses allocations long before it looks full.
        val result: BuildResult = fixture.run(root, "-Pheap=128m", "-PtestMemoryWarnPercent=50", "-PtestHangLimitSeconds=120")
        val output: String = result.output

        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome, output)
        assertTrue("TEST MEMORY: worker pid" in output, "a worker that ended nearly full must be reported:\n$output")
        assertTrue("TEST WORKER OUT OF MEMORY" !in output, output)
        val summary: String = File(root, "build/test-memory/test/summary.txt").readText()
        assertTrue("KeepsTest" in summary, "the summary names the class after which the memory stayed in use:\n$summary")
    }

    @Test
    fun `a worker that frees what it used passes without a memory warning`() {
        val root: File = fixture.single(
            mapOf(
                "FreesTest" to memoryHelpers + "\n" + """
                    @Test public void usesAndFrees() { keep(60); KEPT.clear(); churn(600); }
                """.trimIndent(),
            ),
        )

        val result: BuildResult = fixture.run(root, "-Pheap=128m", "-PtestMemoryWarnPercent=50", "-PtestHangLimitSeconds=120")

        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome, result.output)
        assertTrue("TEST MEMORY" !in result.output, "memory that was freed is not reported:\n${result.output}")
        assertTrue(File(root, "build/test-memory/test/summary.txt").isFile, "the summary is written for every run")
    }

    @Test
    fun `a worker that lives past a check is named in the summary, which needs its real command line`() {
        // Collections first (a worker with no log is never asked), then a wait of several 1 s checks: the watchdog asks the
        // system for the command line of the live worker (PowerShell on Windows, where the JVM has none).
        val root: File = fixture.single(
            mapOf(
                "LivesTest" to memoryHelpers + "\n" + """
                    @Test public void collectsThenWaits() throws Exception { churn(200); Thread.sleep(4_000L); }
                """.trimIndent(),
            ),
        )

        val result: BuildResult = fixture.run(root, "-Pheap=128m", "-PtestHangLimitSeconds=120")

        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome, result.output)
        val line: String = File(root, "build/test-memory/test/summary.txt").readLines().first { it.startsWith("pid ") }
        assertTrue(Regex("""^pid \d+ {2}Gradle Test Executor \d+ {2}classes 1 """).containsMatchIn(line), "the worker must be named:\n$line")
    }

    @Test
    fun `workers replaced by forkEvery are all in the summary`() {
        val root: File = fixture.single(fixture.pidRecordingClasses(4))

        val result: BuildResult = fixture.run(root, "-PtestForkEvery=2", "-Pheap=128m")

        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome, result.output)
        val summary: String = File(root, "build/test-memory/test/summary.txt").readText()
        val summarised: Int = summary.lines().count { it.startsWith("pid ") }
        assertEquals(fixture.pidsOf(root).values.toSet().size, summarised, "one line per worker:\n$summary")
    }

    @Test
    fun `a hung test does not take down the workers of another project`() {
        val result: BuildResult = fixture.twoProjects(
            mapOf("HangsTest" to "@Test public void hangs() throws Exception { Thread.sleep(3_600_000L); }"),
        )

        assertEquals(TaskOutcome.FAILED, result.task(":hangs:test")?.outcome, result.output)
        assertEquals(TaskOutcome.SUCCESS, result.task(":works:test")?.outcome, "the healthy project must finish:\n${result.output}")
    }

    @Test
    fun `a hang in a frame that does not name the test class is still ended and only in its own project`() {
        // The block is in a rule's teardown, after the test method returned: no frame of the dump names RuleHangTest.
        val result: BuildResult = fixture.twoProjects(
            mapOf(
                // Not a nested class of the test: its frames would carry the test class name and the dump would locate it.
                "Blocker" to """
                    public static class BlockingRule implements org.junit.rules.TestRule {
                        public org.junit.runners.model.Statement apply(org.junit.runners.model.Statement base, org.junit.runner.Description d) {
                            return new org.junit.runners.model.Statement() { public void evaluate() throws Throwable {
                                base.evaluate();
                                Thread.sleep(3_600_000L);
                            } };
                        }
                    }
                """.trimIndent(),
                "RuleHangTest" to """
                    @org.junit.Rule public Blocker.BlockingRule rule = new Blocker.BlockingRule();
                    @Test public void bodyEnds() {}
                """.trimIndent(),
            ),
        )

        assertEquals(TaskOutcome.FAILED, result.task(":hangs:test")?.outcome, result.output)
        assertTrue("HUNG TEST: RuleHangTest.bodyEnds" in result.output, result.output)
        assertEquals(TaskOutcome.SUCCESS, result.task(":works:test")?.outcome, "the healthy project must finish:\n${result.output}")
    }

    @Test
    fun `a test under the limit is not killed while another test of the task is slow`() {
        val root: File = fixture.single(
            mapOf(
                "TwoTest" to """
                    @Test public void first() throws Exception { Thread.sleep(2_000L); }
                    @Test public void second() throws Exception { Thread.sleep(2_000L); }
                """.trimIndent(),
            ),
        )

        val result: BuildResult = fixture.run(root, "-PtestHangLimitSeconds=4")

        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome)
        assertTrue("HUNG TEST" !in result.output, "the limit is per test, not per task:\n${result.output}")
    }
}
