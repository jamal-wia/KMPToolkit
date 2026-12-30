package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The decisions of the test-worker watchdog on exact inputs: what a collection log line says, when a worker is out of
 * memory, which classes the memory stayed in use after, how a Windows command line is read. No clock, no JVM, no
 * thread: the verdict is a function of the numbers, so these checks are the deterministic proof that a worker that
 * runs out of memory is named, while [TestWorkerWatchdogTest] shows the real worker is ended by it.
 */
class TestWorkerMemoryTest {

    private fun pause(at: Long, before: Int, after: Int, heap: Int = 100, ms: Double = 1.0): GcPause =
        GcPause(at, before, after, heap, ms)

    @Test
    fun `a G1 pause line is read and any other line is not`() {
        val pause: GcPause = assertNotNull(gcPauseOf("[1700000001234ms] GC(7) Pause Young (Normal) (G1 Evacuation Pause) 24M->5M(64M) 3.456ms"))
        assertEquals(1700000001234L, pause.atMs)
        assertEquals(24, pause.beforeMb)
        assertEquals(5, pause.afterMb)
        assertEquals(64, pause.heapMb)
        assertEquals(3.456, pause.pauseMs)
        assertEquals(12.5, assertNotNull(gcPauseOf("[1ms] GC(1) Pause Full (Allocation Failure) 60M->58M(64M) 12,5ms")).pauseMs)
        assertNull(gcPauseOf("[1700000001234ms] GC(7) Concurrent Mark Cycle"))
        assertNull(gcPauseOf("[1700000001234ms] Using G1"))
        assertNull(gcPauseOf("[1700000001234ms] GC(7) Pause Young (Normal) (G1 Evacuation Pause) 24M->5"))
    }

    @Test
    fun `heap sizes are read as -Xmx writes them`() {
        assertEquals(512, megabytesOf("512m"))
        assertEquals(512, megabytesOf("512M"))
        assertEquals(2048, megabytesOf("2g"))
        assertEquals(64, megabytesOf("65536k"))
        assertEquals(1, megabytesOf("1048576"))
        assertNull(megabytesOf(null))
        assertNull(megabytesOf("lots"))
    }

    @Test
    fun `a worker that collects most of the window and frees nothing is out of memory`() {
        // Ten seconds of the last ten: one 800 ms pause per second, each giving back 1 of 100 MB.
        val window = 10_000L
        val pauses: List<GcPause> = (0..20).map { second: Int -> pause(at = second * 1000L, before = 98, after = 97, ms = 800.0) }
        val verdict: OutOfMemoryVerdict = assertNotNull(outOfMemoryVerdictOf(pauses, nowMs = 20_000L, windowMs = window))
        assertEquals(97, verdict.heldMb)
        assertEquals(100, verdict.heapMb)
        assertTrue(verdict.collecting >= 0.5, "collecting ${verdict.collecting}")
        assertTrue(verdict.freedPercent < 5.0, "freed ${verdict.freedPercent}")
    }

    @Test
    fun `a collection that code asked for is read as requested`() {
        assertTrue(assertNotNull(gcPauseOf("[1ms] GC(1) Pause Full (System.gc()) 103M->103M(354M) 31.811ms")).requested)
        assertTrue(assertNotNull(gcPauseOf("[1ms] GC(1) Pause Full (Heap Inspection Initiated GC) 98M->98M(337M) 26.489ms")).requested)
        assertTrue(!assertNotNull(gcPauseOf("[1ms] GC(1) Pause Full (G1 Compaction Pause) 508M->485M(512M) 163.555ms")).requested)
        assertTrue(!assertNotNull(gcPauseOf("[1ms] GC(1) Pause Young (Concurrent Start) (G1 Humongous Allocation) 68M->68M(237M) 2.364ms")).requested)
    }

    @Test
    fun `a worker that keeps calling System gc on a small heap is not out of memory`() {
        // The shape of the uploader worker that was ended wrongly: 449 explicit full collections of about 37 ms each,
        // 103 MB in use of 354 MB, nothing to give back because nothing was garbage.
        val pauses: List<GcPause> = (0..20).flatMap { second: Int ->
            (0 until 20).map { call: Int -> GcPause(second * 1000L + call * 40L, 103, 103, 354, 36.0, requested = true) }
        }
        assertNull(outOfMemoryVerdictOf(pauses, nowMs = 20_000L, windowMs = 10_000L))
    }

    @Test
    fun `a full heap is still out of memory when explicit collections are mixed in`() {
        val own: List<GcPause> = (0..20).map { second: Int -> pause(at = second * 1000L, before = 508, after = 505, heap = 512, ms = 700.0) }
        val asked: List<GcPause> = (0..20).map { second: Int -> GcPause(second * 1000L + 500L, 505, 505, 512, 5.0, requested = true) }
        assertNotNull(outOfMemoryVerdictOf(own + asked, nowMs = 20_000L, windowMs = 10_000L))
    }

    @Test
    fun `much garbage that is given back is not out of memory`() {
        val pauses: List<GcPause> = (0..20).map { second: Int -> pause(at = second * 1000L, before = 90, after = 10, ms = 800.0) }
        assertNull(outOfMemoryVerdictOf(pauses, nowMs = 20_000L, windowMs = 10_000L))
    }

    @Test
    fun `a full heap that is hardly collected is not out of memory`() {
        // Retained 97 MB but only 10 ms of every second spent collecting: slow, not drowning.
        val pauses: List<GcPause> = (0..20).map { second: Int -> pause(at = second * 1000L, before = 98, after = 97, ms = 10.0) }
        assertNull(outOfMemoryVerdictOf(pauses, nowMs = 20_000L, windowMs = 10_000L))
    }

    @Test
    fun `a log shorter than the window says nothing`() {
        val pauses: List<GcPause> = (15..20).map { second: Int -> pause(at = second * 1000L, before = 98, after = 97, ms = 900.0) }
        assertNull(outOfMemoryVerdictOf(pauses, nowMs = 20_000L, windowMs = 10_000L))
        assertNull(outOfMemoryVerdictOf(emptyList(), nowMs = 20_000L, windowMs = 10_000L))
    }

    @Test
    fun `just over half of the window collecting counts and just under does not`() {
        fun pausesWith(ms: Double): List<GcPause> = (0..20).map { second: Int -> pause(at = second * 1000L, before = 98, after = 97, ms = ms) }
        // One pause per second, 11 of them inside the 10 s window (the edge is inside): 5500 ms of 10000 is over half, 4400 is under.
        assertNotNull(outOfMemoryVerdictOf(pausesWith(500.0), nowMs = 20_000L, windowMs = 10_000L))
        assertNull(outOfMemoryVerdictOf(pausesWith(400.0), nowMs = 20_000L, windowMs = 10_000L))
    }

    @Test
    fun `the class after which the memory stayed in use is named first`() {
        // The floor rises from 10 to 60 MB while Big runs, and stays there through Later.
        val pauses: List<GcPause> = listOf(
            pause(1_000L, 20, 10), pause(2_000L, 70, 60), pause(3_000L, 65, 60), pause(4_000L, 66, 60),
        )
        val classes: List<ClassRun> = listOf(
            ClassRun("Gradle Test Executor 1", "Small", 0L, 999L),
            ClassRun("Gradle Test Executor 1", "Big", 1_001L, 2_000L),
            ClassRun("Gradle Test Executor 1", "Later", 2_001L, 4_000L),
        )
        val growth: List<Pair<Double, String>> = memoryGrowthByClass(pauses, classes)
        assertEquals("Big", growth.first().second)
        assertEquals(50.0, growth.first().first)
        assertTrue(growth.none { it.second == "Later" }, "Later added nothing: $growth")
    }

    @Test
    fun `what stays in use is the level twenty collections in a row did not get under`() {
        assertEquals(0, retainedMb(emptyList()))
        val saw: List<GcPause> = (1..40).map { pause(it * 100L, 90, if (it % 2 == 0) 20 else 80) }
        // Every window of 20 holds a 20: the floor is 20, not the 80 of the odd collections.
        assertEquals(20, retainedMb(saw))
        val risen: List<GcPause> = (1..10).map { pause(it * 100L, 90, 30) } + (11..40).map { pause(it * 100L, 90, 70) }
        assertEquals(70, retainedMb(risen))
    }

    @Test
    fun `a worker is told apart by the work folder of its own task on any separator`() {
        val marker: String = workerMarkerOf(java.io.File("/repo/mod/build/tmp/jvmTest/work"))
        assertTrue(isWorkerOf("java -Dorg.gradle.internal.worker.tmpdir=/repo/mod/build/tmp/jvmTest/work -cp x Gradle Test Executor 3", marker))
        assertTrue(isWorkerOf("java -Dorg.gradle.internal.worker.tmpdir=\\repo\\mod\\build\\tmp\\jvmTest\\work -cp x", marker))
        assertTrue(!isWorkerOf("java -Dorg.gradle.internal.worker.tmpdir=/repo/other/build/tmp/jvmTest/work", marker))
        assertTrue(!isWorkerOf("", marker))
    }

    @Test
    fun `the PowerShell answer is read into pids and command lines and noise is ignored`() {
        val answer = "\r\n1234|C:\\jdk\\bin\\java.exe -Dx=1 \"Gradle Test Executor 5\"\r\nnot a line\r\n77|a|b\r\n"
        val lines: Map<Long, String> = parseWindowsCommandLines(answer)
        assertEquals(setOf(1234L, 77L), lines.keys)
        assertTrue("Gradle Test Executor 5" in lines.getValue(1234L))
        assertEquals("a|b", lines.getValue(77L))
    }
}
