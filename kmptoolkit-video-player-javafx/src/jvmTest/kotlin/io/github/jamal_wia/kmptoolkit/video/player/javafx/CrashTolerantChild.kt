package io.github.jamal_wia.kmptoolkit.video.player.javafx

import java.io.File
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue
import kotlin.test.fail

/** What [runChildRetryingKnownCrash] saw in its last (successful or non-crashing) attempt. */
internal class ChildRun(val exit: Int, val output: String, val attempts: Int, val knownCrashes: List<String>) {

    /** The `RESULT key=value` lines of the output. */
    fun results(): Map<String, String> = output.lines().filter { it.startsWith("RESULT ") }.associate {
        val pair: List<String> = it.removePrefix("RESULT ").split("=", limit = 2)
        pair[0] to pair.getOrElse(1) { "" }
    }
}

/**
 * Starts `mainClass` in a child JVM (test classpath, crash flags of [childJvmCrashGuardArgs]) and returns
 * its output. The known environment crash (OpenJFX macOS display link race, `docs/kmptoolkit-video-player-javafx/05-platform-notes.md`, section "Known issue: releasing a video player on macOS can crash the JVM")
 * has two forms, and an attempt that ends in either is repeated, up to [maxAttempts] in all:
 *  - exit value 137 or 134 together with an `hs_err` file of that child whose problematic frame is in CoreVideo
 *    (`CVHWTime::reset`);
 *  - exit value 133 (SIGTRAP; HotSpot never sees it, so there is no `hs_err`) together with a ReportCrash `.ips` report
 *    of that child's pid, written after the child started, whose faulting stack is `CFGetTypeID` under
 *    `CVDisplayLinkStart` (see [isKnownDisplayLinkTrapReport]). The report is looked for in [reportsDir] and may land a
 *    few seconds after the exit, so it is waited for up to [reportWaitMs].
 * Every other exit value, a 133 without such a report, any other crash, a hang past [timeoutS], or [maxAttempts]
 * known crashes in a row fails the calling test. [hsErrDir] is where the child writes its crash log (the build's
 * `hs_err` directory by default).
 */
internal fun runChildRetryingKnownCrash(
    mainClass: String,
    args: List<String> = emptyList(),
    timeoutS: Long = 180L,
    maxAttempts: Int = 3,
    hsErrDir: String? = System.getProperty(HS_ERR_DIR_PROPERTY),
    reportsDir: File = defaultDiagnosticReportsDir(),
    reportWaitMs: Long = 20_000L,
): ChildRun {
    val java: String = File(File(System.getProperty("java.home"), "bin"), "java").path
    val knownCrashes: MutableList<String> = mutableListOf()
    for (attempt: Int in 1..maxAttempts) {
        // timing-hygiene-ignore: TH2 producer the start of the attempt, to tell a fresh crash report from an old one by its file time
        val startedAtMillis: Long = System.currentTimeMillis()
        val process: Process = ProcessBuilder(
            listOf(java) + forwardedTestKnobs() + childJvmCrashGuardArgs(hsErrDir) + listOf("-cp", System.getProperty("java.class.path"), mainClass) + args,
        ).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = Thread { process.inputStream.bufferedReader().forEachLine { output.appendLine(it) } }.apply { isDaemon = true; start() }
        val finished: Boolean = process.waitFor(timeoutS, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        reader.join(5_000L)
        assertTrue(finished, "child JVM $mainClass hung (attempt $attempt):\n$output")
        val exit: Int = process.exitValue()
        if (exit == SIGTRAP_EXIT) {
            val report: File? = awaitDisplayLinkTrapReport(reportsDir, process.pid(), startedAtMillis, reportWaitMs)
            if (report == null) {
                fail(
                    "child JVM $mainClass exited with $SIGTRAP_EXIT and no crash report of pid ${process.pid()} written after its start in ${reportsDir.path} " +
                        "names the known CFGetTypeID / CVDisplayLinkStart stack:\n$output",
                )
            }
            knownCrashes += report.name
            System.err.println("KNOWN-CRASH-RETRY $mainClass attempt $attempt sigtrap-report=${report.name}")
            continue
        }
        if (exit != 137 && exit != 134) return ChildRun(exit, output.toString(), attempt, knownCrashes)
        val log = File(hsErrDir.orEmpty(), "hs_err_pid${process.pid()}.log")
        val frame: String = if (log.isFile) problematicFrame(log) else ""
        if ("CoreVideo" !in frame) {
            fail("child JVM $mainClass crashed with exit $exit and this is not the known CoreVideo crash (hs_err ${log.path}, frame '$frame'):\n$output")
        }
        knownCrashes += log.name
        System.err.println("KNOWN-CRASH-RETRY $mainClass attempt $attempt hs_err=${log.name}")
    }
    fail("child JVM $mainClass hit the known CoreVideo crash in $maxAttempts of $maxAttempts attempts: $knownCrashes")
}

/** 128 + SIGTRAP: how a JVM ends when the trap is raised on a non-Java thread, which HotSpot's handler (and so `-XX:OnError`) never sees. */
internal const val SIGTRAP_EXIT: Int = 133

/** Where macOS ReportCrash writes the crash report of a user process. */
internal fun defaultDiagnosticReportsDir(): File = File(System.getProperty("user.home").orEmpty(), "Library/Logs/DiagnosticReports")

private val NEVER: CountDownLatch = CountDownLatch(1)

/**
 * The newest `java*.ips` of [reportsDir] that was written no earlier than [startedAtMillis] (less the granularity of the file
 * system's time) and that [isKnownDisplayLinkTrapReport] accepts for [pid], waiting up to [waitMs] for it to appear; null if none.
 * The report is written by ReportCrash after the process is gone, so a missing file right after the exit is not yet a verdict.
 */
internal fun awaitDisplayLinkTrapReport(reportsDir: File, pid: Long, startedAtMillis: Long, waitMs: Long): File? {
    // timing-hygiene-ignore: TH2 bound the real-time wait for ReportCrash to write the report of a process that is already gone
    val deadline: Long = System.nanoTime() + waitMs * 1_000_000L
    while (true) {
        val found: File? = reportsDir.listFiles { f: File -> f.isFile && f.name.startsWith("java") && f.name.endsWith(".ips") }.orEmpty()
            .filter { it.lastModified() >= startedAtMillis - REPORT_TIME_SLACK_MS }
            .sortedByDescending { it.lastModified() }
            .firstOrNull { f: File -> runCatching { isKnownDisplayLinkTrapReport(f.readText(), pid) }.getOrDefault(false) }
        if (found != null) return found
        // timing-hygiene-ignore: TH2 bound the real-time wait for ReportCrash to write the report of a process that is already gone
        if (System.nanoTime() - deadline >= 0L) return null
        NEVER.await(REPORT_POLL_MS, TimeUnit.MILLISECONDS)
    }
}

private const val REPORT_TIME_SLACK_MS: Long = 2_000L
private const val REPORT_POLL_MS: Long = 250L

/**
 * Whether [text], a ReportCrash `.ips` report (a header line and a JSON body), is the known OpenJFX display link crash of the
 * process [pid]: the body names that pid, the exception is `EXC_BREAKPOINT` / `SIGTRAP`, and the faulting thread's stack has
 * `CFGetTypeID` and, after it, `CVDisplayLinkStart` among its first [FRAMES_CHECKED] frames (AVFMediaPlayer starts a display
 * link that `dispose()` has already freed; CoreFoundation's type check traps on the dangling object). Anything else, an
 * unreadable report included, is false: such a crash is a finding, not the known environment crash.
 *
 * The report is read as text, not as JSON (the test classpath has no JSON reader): the faulting thread is the one the
 * body's `faultingThread` index names among the `frames` arrays in order.
 */
internal fun isKnownDisplayLinkTrapReport(text: String, pid: Long): Boolean {
    val reportPid: Long = Regex(""""pid"\s*:\s*(\d+)""").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: return false
    if (reportPid != pid) return false
    if (Regex(""""type"\s*:\s*"EXC_BREAKPOINT"""").find(text) == null) return false
    if (Regex(""""signal"\s*:\s*"SIGTRAP"""").find(text) == null) return false
    val faulting: Int = Regex(""""faultingThread"\s*:\s*(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return false
    val starts: List<Int> = Regex(""""frames"\s*:\s*\[""").findAll(text).map { it.range.first }.toList()
    if (faulting >= starts.size) return false
    val end: Int = starts.getOrElse(faulting + 1) { text.length }
    val symbols: List<String> = Regex(""""symbol"\s*:\s*"([^"]*)"""").findAll(text.substring(starts[faulting], end))
        .map { it.groupValues[1] }.take(FRAMES_CHECKED).toList()
    val trap: Int = symbols.indexOfFirst { it.startsWith("CFGetTypeID") }
    val start: Int = symbols.indexOfFirst { it.startsWith("CVDisplayLinkStart") }
    return trap >= 0 && start > trap
}

private const val FRAMES_CHECKED: Int = 8

/**
 * Every `kmptoolkit.test.*` system property of [properties] (this JVM's by default) as a `-D` argument, so a knob
 * given to the Gradle run (`-Pkmptoolkit.test.r9.rel.seeds=20`) reaches the child JVM as it reaches the test JVM;
 * the child no longer inherits knobs from the environment. The crash guard's own [HS_ERR_DIR_PROPERTY] is not a
 * knob and is left out: the caller's directory comes from [childJvmCrashGuardArgs], whatever the argument order.
 */
internal fun forwardedTestKnobs(properties: Properties = System.getProperties()): List<String> = properties.stringPropertyNames()
    .filter { it.startsWith("kmptoolkit.test.") && it != HS_ERR_DIR_PROPERTY }
    .sorted()
    .map { "-D$it=${properties.getProperty(it)}" }

private fun problematicFrame(log: File): String {
    val lines: List<String> = log.readLines()
    val at: Int = lines.indexOfFirst { it.startsWith("# Problematic frame:") }
    return if (at >= 0 && at + 1 < lines.size) lines[at + 1] else ""
}
