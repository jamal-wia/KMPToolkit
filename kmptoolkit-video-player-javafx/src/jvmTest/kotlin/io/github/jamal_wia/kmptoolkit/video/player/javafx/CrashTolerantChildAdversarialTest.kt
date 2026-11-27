package io.github.jamal_wia.kmptoolkit.video.player.javafx

import java.io.File
import java.nio.file.Files
import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The retry path of [runChildRetryingKnownCrash], without JavaFX: a child that halts with 137 after writing an
 * `hs_err` naming CoreVideo is retried and then passes; the same crash with another frame, or three known
 * crashes in a row, fails. The SIGTRAP form (JFX-T: exit 133, no `hs_err`, a ReportCrash `.ips` of the child) is retried only with
 * a fresh report of that pid whose faulting stack is the known one; every other 133 fails. Every child is bounded by the
 * helper's own timeout.
 */
class CrashTolerantChildAdversarialTest {

    /** A scratch directory per test class: the fake crash logs must not land among the real ones in build/hs_err. */
    private val scratch: File = Files.createTempDirectory("kmptoolkit-crash-retry").toFile()

    @AfterTest
    fun deleteScratch() {
        scratch.deleteRecursively()
    }

    private fun marker(): File = File(File(Files.createTempDirectory(scratch.toPath(), "case").toString()), "marker")

    @Test
    fun `a child that crashes once with the known CoreVideo frame is retried and passes`() {
        val run: ChildRun = runChildRetryingKnownCrash(CrashRetryMain::class.java.name, listOf(marker().path), timeoutS = 60L, hsErrDir = scratch.path)
        assertEquals(2, run.attempts, run.output)
        assertEquals(0, run.exit, run.output)
        assertEquals(1, run.knownCrashes.size)
        assertEquals("true", run.results()["survived"], run.output)
    }

    @Test
    fun `a crash whose frame is not CoreVideo fails at once`() {
        assertFailsWith<AssertionError> {
            runChildRetryingKnownCrash(CrashRetryMain::class.java.name, listOf(marker().path, "other"), timeoutS = 60L, hsErrDir = scratch.path)
        }
    }

    @Test
    fun `an exit of 137 with no hs_err is not retried and fails`() {
        val failure: AssertionError = assertFailsWith<AssertionError> {
            runChildRetryingKnownCrash(CrashRetryMain::class.java.name, listOf(marker().path, "nolog"), timeoutS = 60L, hsErrDir = scratch.path)
        }
        assertTrue("not the known CoreVideo crash" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `three known crashes in a row fail`() {
        val failure: AssertionError = assertFailsWith<AssertionError> {
            runChildRetryingKnownCrash(CrashRetryMain::class.java.name, listOf(marker().path, "always"), timeoutS = 60L, hsErrDir = scratch.path)
        }
        assertTrue("3 of 3" in failure.message.orEmpty(), failure.message)
    }

    // ---- JFX-T: the SIGTRAP form (exit 133, no hs_err, a ReportCrash .ips of the child) ----

    private fun reportsDir(): File = Files.createTempDirectory(scratch.toPath(), "reports").toFile()

    private fun trapChild(mode: String, reports: File): ChildRun =
        runChildRetryingKnownCrash(
            CrashRetryMain::class.java.name,
            listOf(marker().path, mode, reports.path),
            timeoutS = 60L,
            hsErrDir = scratch.path,
            reportsDir = reports,
            reportWaitMs = 1_500L,
        )

    @Test
    fun `a child that exits 133 with a fresh report of the known display link stack is retried and passes`() {
        val reports: File = reportsDir()
        val run: ChildRun = trapChild("trap", reports)
        assertEquals(2, run.attempts, run.output)
        assertEquals(0, run.exit, run.output)
        assertEquals(1, run.knownCrashes.size, run.knownCrashes.toString())
        assertTrue(run.knownCrashes.single().endsWith(".ips"), run.knownCrashes.toString())
        assertEquals("true", run.results()["survived"], run.output)
    }

    @Test
    fun `an exit of 133 with no report at all is a failure and is not retried`() {
        val failure: AssertionError = assertFailsWith<AssertionError> { trapChild("trapnoreport", reportsDir()) }
        assertTrue("exited with 133" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `an exit of 133 whose report has another faulting stack is a failure`() {
        val failure: AssertionError = assertFailsWith<AssertionError> { trapChild("trapother", reportsDir()) }
        assertTrue("exited with 133" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `an exit of 133 whose report names another pid is a failure`() {
        assertFailsWith<AssertionError> { trapChild("trapotherpid", reportsDir()) }
    }

    @Test
    fun `an exit of 133 whose only report is older than the child is a failure`() {
        assertFailsWith<AssertionError> { trapChild("trapstale", reportsDir()) }
    }

    @Test
    fun `an exit of 133 never retries a crash that keeps coming`() {
        val failure: AssertionError = assertFailsWith<AssertionError> { trapChild("trapalways", reportsDir()) }
        assertTrue("3 of 3" in failure.message.orEmpty(), failure.message)
    }

    // The recogniser, on fixture text: no crash is needed.

    @Test
    fun `the recogniser accepts the known stack of the child's own pid`() {
        assertTrue(isKnownDisplayLinkTrapReport(fakeCrashReport(4711L), 4711L))
        assertTrue(isKnownDisplayLinkTrapReport(fakeCrashReport(4711L, faultingThread = 0), 4711L), "the faulting thread may come first")
    }

    @Test
    fun `the recogniser refuses another pid`() {
        assertFalse(isKnownDisplayLinkTrapReport(fakeCrashReport(4711L), 4712L))
    }

    @Test
    fun `the recogniser refuses another exception or signal`() {
        assertFalse(isKnownDisplayLinkTrapReport(fakeCrashReport(4711L, exceptionType = "EXC_BAD_ACCESS", signal = "SIGSEGV"), 4711L))
        assertFalse(isKnownDisplayLinkTrapReport(fakeCrashReport(4711L, signal = "SIGABRT"), 4711L))
        assertFalse(isKnownDisplayLinkTrapReport(fakeCrashReport(4711L, exceptionType = "EXC_CRASH"), 4711L))
    }

    @Test
    fun `the recogniser refuses a faulting stack that is not the known one`() {
        assertFalse(isKnownDisplayLinkTrapReport(fakeCrashReport(4711L, faultingSymbols = listOf("__CF_IS_OBJC", "CFRetain", "objc_msgSend")), 4711L))
        assertFalse(
            isKnownDisplayLinkTrapReport(fakeCrashReport(4711L, faultingSymbols = listOf("CVDisplayLinkStart", "CFGetTypeID", "x")), 4711L),
            "CFGetTypeID must be under CVDisplayLinkStart, not the other way round",
        )
        assertFalse(isKnownDisplayLinkTrapReport(fakeCrashReport(4711L, faultingSymbols = listOf("CFGetTypeID")), 4711L), "one of the two frames only")
    }

    @Test
    fun `the recogniser reads the faulting thread and not another one`() {
        assertFalse(
            isKnownDisplayLinkTrapReport(fakeCrashReport(4711L, faultingSymbols = listOf("x", "y"), otherSymbols = KNOWN_TRAP_STACK), 4711L),
            "the known stack on a thread that did not fault is not the crash",
        )
        assertFalse(
            isKnownDisplayLinkTrapReport(fakeCrashReport(4711L, faultingThread = 0, faultingSymbols = listOf("x", "y"), otherSymbols = KNOWN_TRAP_STACK), 4711L),
        )
    }

    @Test
    fun `the recogniser refuses the known frames below the first eight`() {
        val deep: List<String> = List(8) { "frame$it" } + listOf("CFGetTypeID", "CVDisplayLinkStart")
        assertFalse(isKnownDisplayLinkTrapReport(fakeCrashReport(4711L, faultingSymbols = deep), 4711L))
    }

    @Test
    fun `the recogniser refuses empty, truncated and unrelated text`() {
        assertFalse(isKnownDisplayLinkTrapReport("", 4711L))
        assertFalse(isKnownDisplayLinkTrapReport("not a crash report at all", 4711L))
        assertFalse(isKnownDisplayLinkTrapReport(fakeCrashReport(4711L).take(120), 4711L), "a report cut off before its threads")
        assertFalse(isKnownDisplayLinkTrapReport(fakeCrashReport(4711L).replace("\"faultingThread\" : 1,", ""), 4711L), "no faulting thread named")
        assertFalse(isKnownDisplayLinkTrapReport(fakeCrashReport(4711L).replace("\"faultingThread\" : 1,", "\"faultingThread\" : 9,"), 4711L), "a faulting thread that is not there")
    }

    @Test
    fun `the report search takes the newest accepted report of the pid written after the start and nothing older`() {
        val reports: File = reportsDir()
        // timing-hygiene-ignore: TH2 producer the file times of the fixture reports are set relative to this reading, no code waits on it
        val now: Long = System.currentTimeMillis()
        File(reports, "java-old.ips").apply { writeText(fakeCrashReport(4711L)); setLastModified(now - 3_600_000L) }
        assertEquals(null, awaitDisplayLinkTrapReport(reports, 4711L, now, 100L), "a report from an hour before the start is not this crash")
        File(reports, "other-process.ips").apply { writeText(fakeCrashReport(4711L)); setLastModified(now + 1_000L) }
        assertEquals(null, awaitDisplayLinkTrapReport(reports, 4711L, now, 100L), "only java*.ips reports count")
        File(reports, "java-wrongpid.ips").apply { writeText(fakeCrashReport(4712L)); setLastModified(now + 1_000L) }
        assertEquals(null, awaitDisplayLinkTrapReport(reports, 4711L, now, 100L), "a report of another pid is not this crash")
        val fresh: File = File(reports, "java-fresh.ips").apply { writeText(fakeCrashReport(4711L)); setLastModified(now + 1_000L) }
        assertEquals(fresh, awaitDisplayLinkTrapReport(reports, 4711L, now, 100L))
    }

    @Test
    fun `the report search with no reports directory finds nothing and does not throw`() {
        // timing-hygiene-ignore: TH2 producer the start time handed to a search of an absent directory, no code waits on it
        val now: Long = System.currentTimeMillis()
        assertEquals(null, awaitDisplayLinkTrapReport(File(scratch, "does-not-exist"), 4711L, now, 100L))
    }

    @Test
    fun `the knobs forwarded to a child JVM keep every kmptoolkit test property except the crash log directory`() {
        val properties: Properties = Properties().apply {
            setProperty("kmptoolkit.test.r9.rel.seeds", "20")
            setProperty("kmptoolkit.test.seed", "777")
            setProperty(HS_ERR_DIR_PROPERTY, File(scratch, "parent-hs-err").path)
            setProperty("kmptoolkit.soak.steps", "5")
            setProperty("user.dir", "somewhere")
        }
        assertEquals(
            listOf("-Dkmptoolkit.test.r9.rel.seeds=20", "-Dkmptoolkit.test.seed=777"),
            forwardedTestKnobs(properties),
            "only the kmptoolkit.test knobs are forwarded and the parent's hs_err directory is not one of them",
        )
        val callerDir: String = File(scratch, "caller-hs-err").path
        val args: List<String> = forwardedTestKnobs(properties) + childJvmCrashGuardArgs(callerDir)
        assertEquals(
            listOf("-D$HS_ERR_DIR_PROPERTY=$callerDir"),
            args.filter { it.startsWith("-D$HS_ERR_DIR_PROPERTY=") },
            "the child JVM gets exactly one hs_err directory, the caller's, in either argument order",
        )
    }
}
