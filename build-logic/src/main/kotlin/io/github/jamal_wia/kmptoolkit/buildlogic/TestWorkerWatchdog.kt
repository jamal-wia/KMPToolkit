package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// A test that does not end must not be able to stop a build. Gradle's Test task has no per-test timeout, so a test
// that blocks (a latch nobody opens, a join on a coroutine that never completes, a looper that is busy) holds its
// worker for ever and the run with it. Applied to every Test task by kmptoolkit.testguard (JVM and Android host
// tests; Kotlin/Native tests, such as iosSimulatorArm64Test, are another kind of task and are not covered).
//
//  - a test that has run for more than `-PtestHangLimitSeconds` (default 300) is a HANG. The watchdog saves a thread
//    dump of the worker that runs it under <project>/build/test-hang/, prints which test it was and where the dump is,
//    and kills that worker. Gradle then fails the task ("Process 'Gradle Test Executor N' finished with non-zero exit
//    value"), so the build ends with a failure that names the test, in about the limit, whatever the test was blocked
//    on. That includes a thread that interrupts cannot reach, which is why this is a process kill and not a timeout.
//  - a test that finished but took more than `-PtestSlowLimitSeconds` (default 60) is reported as SLOW, not failed.
//  - a worker that has run out of memory is ended at once and by that name. A full heap does not fail a test: the
//    worker spends its time collecting garbage, every test in it gets slower and slower, and the one that happens to
//    be running crosses the hang limit minutes later, although it left nothing behind itself. So every worker logs its
//    collections to <project>/build/test-memory/<task>/, and a worker that over the last
//    `-PtestMemoryWindowSeconds` (default 30) spent at least half of the time collecting and got back less than 5% of
//    its heap per collection is OUT OF MEMORY ([outOfMemoryVerdictOf]): its class histogram is saved there, the
//    classes after which the memory stayed in use are named, and the worker is killed. At the end of every run
//    summary.txt in that folder says how full each worker got, and a worker that ended above
//    `-PtestMemoryWarnPercent` (default 75) of its heap is reported as a warning with the same list, before it
//    becomes a failure on a machine with fewer workers.
//
// The 300 s hang limit is the template's measured calibration (the 99th percentile test takes one second, the longest
// legitimate one took 102 s inside a full parallel run on a loaded machine); a module whose tests really take longer
// raises it for one run with the property.

/** The knobs of the watchdog, all Gradle properties; [of] reads them, a test passes its own. */
internal class WatchdogSettings(
    val hangLimitSeconds: Long,
    val slowLimitSeconds: Long,
    val checkEverySeconds: Long,
    val memoryWindowSeconds: Long,
    val memoryWarnPercent: Int,
) {
    companion object {
        fun of(project: Project): WatchdogSettings {
            fun long(name: String, default: Long): Long = project.providers.gradleProperty(name).orNull?.toLongOrNull() ?: default
            return WatchdogSettings(
                hangLimitSeconds = long("testHangLimitSeconds", 300L),
                slowLimitSeconds = long("testSlowLimitSeconds", 60L),
                checkEverySeconds = long("testHangCheckSeconds", 5L),
                memoryWindowSeconds = long("testMemoryWindowSeconds", 30L),
                memoryWarnPercent = project.providers.gradleProperty("testMemoryWarnPercent").orNull?.toIntOrNull() ?: 75,
            )
        }
    }
}

/**
 * Adds the hang and memory watchdog to [testTask]: a collection log for every worker, a listener that knows which
 * classes and tests run, and a daemon thread that checks them every `testHangCheckSeconds` while the task runs.
 */
internal fun installTestWorkerWatchdog(testTask: Test, settings: WatchdogSettings) {
    val buildDir: File = testTask.project.layout.buildDirectory.get().asFile
    val memoryDir: File = buildDir.resolve("test-memory/${testTask.name}")
    val hangDumpDir: File = buildDir.resolve("test-hang")
    val taskPath: String = testTask.path
    val taskName: String = testTask.name

    // Every worker writes its garbage collections to <buildDir>/test-memory/<task>/gc-<pid>.log: how much of the heap
    // was still in use after each one, and how long it took. A relative path (the worker's directory is the
    // project's): an absolute one holds a colon on Windows, which the option reads as its own separator.
    val memoryLog: String = memoryDir.resolve("gc-%p.log").relativeTo(testTask.workingDir).invariantSeparatorsPath
    testTask.jvmArgs("-Xlog:gc:file=$memoryLog:tm:filecount=0")
    testTask.doFirst {
        memoryDir.deleteRecursively()
        memoryDir.mkdirs()
    }

    val state = WatchdogState(testTask, settings, memoryDir, hangDumpDir, buildDir, taskPath, taskName)
    testTask.addTestListener(state.listener)
    testTask.doFirst { state.start() }
}

/** Everything the watchdog of one task knows. Lives for one execution of the task. */
internal class WatchdogState(
    private val testTask: Test,
    private val settings: WatchdogSettings,
    private val memoryDir: File,
    private val hangDumpDir: File,
    private val buildDir: File,
    private val taskPath: String,
    private val taskName: String,
) {
    private val logger = testTask.logger
    private val running: MutableMap<String, Long> = ConcurrentHashMap()
    private val classRuns: MutableList<ClassRun> = CopyOnWriteArrayList()
    private val openClasses: MutableMap<String, ClassRun> = ConcurrentHashMap()
    private val pausesByPid: MutableMap<Long, MutableList<GcPause>> = ConcurrentHashMap()
    private val executorByPid: MutableMap<Long, String> = ConcurrentHashMap()
    private val logOffsets: MutableMap<Long, Long> = HashMap()
    private val outOfMemory: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val logName: Regex = Regex("""gc-(\d+)\.log""")
    private val executorName: Regex = Regex("""Gradle Test Executor \d+""")

    private fun keyOf(descriptor: TestDescriptor): String = "${descriptor.className}.${descriptor.name}"

    val listener: TestListener = object : TestListener {
        override fun beforeSuite(suite: TestDescriptor) {
            val className: String = suite.className ?: return
            val run = ClassRun(suite.parent?.name.orEmpty(), className, System.currentTimeMillis())
            openClasses["${run.executor}/$className"] = run
            classRuns += run
        }

        override fun afterSuite(suite: TestDescriptor, result: TestResult) {
            val className: String? = suite.className
            if (className != null) {
                openClasses.remove("${suite.parent?.name.orEmpty()}/$className")?.endedAt = System.currentTimeMillis()
            } else if (suite.parent == null) {
                try {
                    summariseMemory()
                } catch (failure: Throwable) {
                    logger.error("test worker watchdog failed to summarise memory: $failure")
                }
            }
        }

        override fun beforeTest(testDescriptor: TestDescriptor) {
            running[keyOf(testDescriptor)] = System.nanoTime()
        }

        override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {
            running.remove(keyOf(testDescriptor))
            val seconds: Long = TimeUnit.MILLISECONDS.toSeconds(result.endTime - result.startTime)
            if (seconds >= settings.slowLimitSeconds) {
                logger.warn("SLOW TEST: ${keyOf(testDescriptor)} took ${seconds}s (report limit ${settings.slowLimitSeconds}s)")
            }
        }
    }

    /** Reads what the workers have logged since the last call. Complete lines only: a half-written one waits. */
    private fun readMemoryLogs() {
        // low-level-sync: blocking-thread - the watchdog thread and Gradle's test-event thread both read the logs, the offsets are plain state
        synchronized(logOffsets) {
            memoryDir.listFiles().orEmpty().forEach { file: File ->
                val pid: Long = logName.matchEntire(file.name)?.groupValues?.get(1)?.toLong() ?: return@forEach
                val from: Long = logOffsets[pid] ?: 0L
                if (file.length() <= from) return@forEach
                val bytes: ByteArray = RandomAccessFile(file, "r").use { log: RandomAccessFile ->
                    log.seek(from)
                    ByteArray((log.length() - from).toInt()).also { log.readFully(it) }
                }
                val complete: Int = bytes.lastIndexOf('\n'.code.toByte()) + 1
                logOffsets[pid] = from + complete
                val pauses: MutableList<GcPause> = pausesByPid.getOrPut(pid) { CopyOnWriteArrayList() }
                pauses += String(bytes, 0, complete, Charsets.UTF_8).lineSequence().mapNotNull { gcPauseOf(it) }.toList()
            }
        }
    }

    /** Which executor each logging worker is, asked while the worker lives: its command line ends with the name. */
    private fun nameWorkers() {
        val unnamed: List<ProcessHandle> = pausesByPid.keys.filter { !executorByPid.containsKey(it) }
            .mapNotNull { pid: Long -> ProcessHandle.of(pid).orElse(null)?.takeIf { it.isAlive } }
        if (unnamed.isEmpty()) return
        commandLinesOf(unnamed).forEach { (pid: Long, line: String) ->
            executorName.findAll(line).lastOrNull()?.let { executorByPid[pid] = it.value }
        }
    }

    private fun classesOf(pid: Long): List<ClassRun> =
        executorByPid[pid]?.let { executor: String -> classRuns.filter { it.executor == executor } } ?: classRuns

    private fun growthLines(pid: Long, count: Int): String =
        memoryGrowthByClass(pausesByPid[pid].orEmpty(), classesOf(pid)).take(count)
            .joinToString("") { (megabytes: Double, name: String) -> "\n    %.0f MB  %s".format(Locale.ROOT, megabytes, name) }

    /** summary.txt: how full every worker got; a warning for one that ended close to its limit. */
    private fun summariseMemory() {
        readMemoryLogs()
        // Read here, not when the task is configured: the module's own build file sets it after the convention plugin.
        val heapLimitMb: Int? = megabytesOf(testTask.maxHeapSize)
        val lines: List<String> = pausesByPid.entries.sortedBy { it.key }.map { (pid: Long, pauses: List<GcPause>) ->
            val retained: Int = retainedMb(pauses)
            val heap: Int = heapLimitMb ?: pauses.maxOfOrNull { it.heapMb } ?: 0
            // A worker that was ended as out of memory has been reported already, and louder.
            if (heapLimitMb != null && pid !in outOfMemory && retained * 100 >= heapLimitMb * settings.memoryWarnPercent) {
                logger.warn(
                    "TEST MEMORY: worker pid $pid (${executorByPid[pid] ?: "unknown executor"}) of $taskPath " +
                        "ended with $retained of $heapLimitMb MB still in use after a collection " +
                        "(warning at ${settings.memoryWarnPercent}%). Memory stayed in use after:${growthLines(pid, 5)}\n" +
                        "  All workers: ${memoryDir.resolve("summary.txt")}",
                )
            }
            // A worker that lived for less than one check was never asked its name: its classes are not known.
            val ran: String = executorByPid[pid]?.let { "${classesOf(pid).size}" } ?: "?"
            "pid $pid  ${executorByPid[pid] ?: "?"}  classes $ran  in use after a collection " +
                "$retained of $heap MB  collecting ${"%.1f".format(Locale.ROOT, pauses.sumOf { it.pauseMs } / 1000)} s" +
                growthLines(pid, 10)
        }
        memoryDir.mkdirs()
        memoryDir.resolve("summary.txt").writeText(lines.joinToString("\n\n", postfix = "\n"))
    }

    /** Ends the worker [pid] when [outOfMemoryVerdictOf] says it is out of memory; `true` when it did. */
    private fun endWorkerOutOfMemory(pid: Long, pauses: List<GcPause>, killed: AtomicBoolean): Boolean {
        val worker: ProcessHandle = ProcessHandle.of(pid).orElse(null)?.takeIf { it.isAlive } ?: return false
        val windowMs: Long = TimeUnit.SECONDS.toMillis(settings.memoryWindowSeconds)
        val verdict: OutOfMemoryVerdict = outOfMemoryVerdictOf(pauses, System.currentTimeMillis(), windowMs) ?: return false
        val histogram: File = memoryDir.resolve("histogram-pid$pid.txt")
        runJdkTool(worker, histogram, "jcmd", "GC.class_histogram")
        killed.set(true)
        outOfMemory += pid
        logger.error(
            "TEST WORKER OUT OF MEMORY: pid $pid (${executorByPid[pid] ?: "unknown executor"}) of $taskPath " +
                "spent ${(verdict.collecting * 100).toInt()}% of the last ${settings.memoryWindowSeconds}s collecting " +
                "garbage, got back ${"%.1f".format(Locale.ROOT, verdict.freedPercent)}% of its heap per collection and " +
                "holds ${verdict.heldMb} of ${verdict.heapMb} MB, after ${classesOf(pid).size} classes. The tests " +
                "running now are slowed by it, they did not fill it: ${running.keys.sorted().joinToString()}. " +
                "Memory stayed in use after:${growthLines(pid, 10)}\n  What fills it: $histogram. Give a worker " +
                "fewer classes (-PtestForkEvery) or free what the classes above leave behind. Killing the worker; " +
                "the build fails.",
        )
        worker.destroyForcibly()
        return true
    }

    /** Starts the daemon thread that checks the task every `testHangCheckSeconds` until the task has executed. */
    fun start() {
        val killed = AtomicBoolean(false)
        var unlocatedChecks = 0
        val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable: Runnable ->
            Thread(runnable, "test-worker-watchdog:$taskPath").apply { isDaemon = true }
        }
        executor.scheduleWithFixedDelay({
            try {
                if (testTask.state.executed) {
                    executor.shutdown()
                    return@scheduleWithFixedDelay
                }
                if (!killed.get()) {
                    readMemoryLogs()
                    nameWorkers()
                    pausesByPid.forEach { (pid: Long, pauses: List<GcPause>) ->
                        if (!killed.get()) endWorkerOutOfMemory(pid, pauses, killed)
                    }
                }
                val now: Long = System.nanoTime()
                val limitNanos: Long = TimeUnit.SECONDS.toNanos(settings.hangLimitSeconds)
                val hung: Map.Entry<String, Long> = running.entries
                    .filter { (_, startedAt: Long) -> now - startedAt > limitNanos }
                    .minByOrNull { it.value }
                    ?: return@scheduleWithFixedDelay
                if (killed.get()) return@scheduleWithFixedDelay

                val seconds: Long = TimeUnit.NANOSECONDS.toSeconds(now - hung.value)
                val workers: List<ProcessHandle> = testWorkersOf(testTask, buildDir)
                val dumpFile: File = hangDumpDir.resolve("$taskName-${System.currentTimeMillis()}.txt")
                val dumps: Map<ProcessHandle, String> = workers.associateWith { worker: ProcessHandle ->
                    runJdkTool(worker, dumpFile.resolveSibling("${dumpFile.nameWithoutExtension}-pid${worker.pid()}.txt"), "jstack")
                }
                // The test may have ended while the dumps were taken: then nobody is hung and nothing is killed.
                if (!running.containsKey(hung.key)) return@scheduleWithFixedDelay
                val className: String = hung.key.substringBeforeLast('.')
                // The worker whose threads mention the test class runs it. When none does, the test is blocked in a
                // frame that does not name it (a rule's teardown, say): the second time this is seen, every worker of
                // THIS task is ended. A build that failed loudly is better than one that waits for ever, and the
                // workers of other tasks are never touched.
                val culprits: List<ProcessHandle> = dumps.filterValues { className in it }.keys.toList()
                    .ifEmpty { if (++unlocatedChecks >= 2) workers else emptyList() }
                if (culprits.isEmpty()) return@scheduleWithFixedDelay
                killed.set(true)
                logger.error(
                    "HUNG TEST: ${hung.key} has been running for ${seconds}s (limit ${settings.hangLimitSeconds}s, " +
                        "-PtestHangLimitSeconds). Thread dumps: ${dumpFile.parentFile}. " +
                        "Killing test worker pid ${culprits.joinToString { it.pid().toString() }}; the build fails.",
                )
                culprits.forEach { it.destroyForcibly() }
            } catch (failure: Throwable) {
                logger.error("test worker watchdog failed: $failure")
            }
        }, settings.checkEverySeconds, settings.checkEverySeconds, TimeUnit.SECONDS)
    }
}
