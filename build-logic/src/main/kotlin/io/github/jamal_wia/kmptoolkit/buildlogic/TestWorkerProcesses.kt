package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.api.tasks.testing.Test
import java.io.File
import java.util.concurrent.TimeUnit

internal val isWindowsHost: Boolean = System.getProperty("os.name").startsWith("Windows")

/**
 * The command line of every process in [handles], by pid. `ProcessHandle.Info` has the command line on Linux and
 * macOS but NOT on Windows (`commandLine()` and `arguments()` are empty there: verified on Windows 11, JDK 21), and a
 * guard that cannot tell whose worker a process is would find no worker and kill nothing, silently, on exactly the
 * machine where a hung build is most expensive. So the ones the JVM cannot answer are asked from the system: one
 * PowerShell call for all of them, made only when a hang is being handled or a worker is being named, not on every
 * check.
 */
internal fun commandLinesOf(handles: List<ProcessHandle>): Map<Long, String> {
    val known: MutableMap<Long, String> = handles.mapNotNull { handle: ProcessHandle ->
        handle.info().commandLine().orElse(null)?.let { handle.pid() to it }
    }.toMap().toMutableMap()
    val missing: List<Long> = handles.map { it.pid() }.filter { it !in known }
    if (!isWindowsHost || missing.isEmpty()) return known
    known += windowsCommandLines(missing)
    return known
}

/** What `Get-CimInstance Win32_Process` says about [pids]. Single quotes only: Java escapes a double quote for CreateProcess in a way PowerShell reads differently. */
private fun windowsCommandLines(pids: List<Long>): Map<Long, String> {
    val script: String = "\$ids = @(${pids.joinToString(",")}); " +
        "Get-CimInstance Win32_Process | Where-Object { \$ids -contains \$_.ProcessId } | " +
        "ForEach-Object { '{0}|{1}' -f \$_.ProcessId, \$_.CommandLine }"
    val process: Process = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script)
        .redirectErrorStream(true)
        .start()
    process.outputStream.close()
    val output: String = process.inputStream.bufferedReader().readText()
    if (!process.waitFor(30, TimeUnit.SECONDS)) process.destroyForcibly()
    return parseWindowsCommandLines(output)
}

/** The `pid|command line` lines of [output] as a map; any other line is ignored. */
internal fun parseWindowsCommandLines(output: String): Map<Long, String> {
    val lines: MutableMap<Long, String> = HashMap()
    output.lineSequence().forEach { line: String ->
        val pid: Long? = line.substringBefore('|').trim().toLongOrNull()
        if (pid != null && '|' in line) lines[pid] = line.substringAfter('|')
    }
    return lines
}

/** The `-Dorg.gradle.internal.worker.tmpdir=` argument Gradle gives every worker of the task whose work folder is [workDir]. */
internal fun workerMarkerOf(workDir: File): String =
    "org.gradle.internal.worker.tmpdir=" + workDir.path

/** Whether [commandLine] belongs to a worker whose marker is [marker]; separators are compared as `/`, a Windows path holds `\`. */
internal fun isWorkerOf(commandLine: String, marker: String): Boolean =
    commandLine.replace('\\', '/').contains(marker.replace('\\', '/'))

/**
 * The test worker JVMs of ONE task. Gradle starts every worker with `-Dorg.gradle.internal.worker.tmpdir=` set to the
 * task's own `<buildDir>/tmp/<task name>/work`, so the command line tells whose worker it is; matching on "Gradle Test
 * Executor" alone would also catch the workers of other projects that the same daemon runs in parallel.
 */
internal fun testWorkersOf(testTask: Test, buildDir: File): List<ProcessHandle> {
    val marker: String = workerMarkerOf(buildDir.resolve("tmp/${testTask.name}/work"))
    val descendants: List<ProcessHandle> = ProcessHandle.current().descendants().toList()
    val lines: Map<Long, String> = commandLinesOf(descendants)
    return descendants.filter { handle: ProcessHandle -> isWorkerOf(lines[handle.pid()].orEmpty(), marker) }
}

/**
 * Runs [tool] (`jstack`, `jcmd`) of the worker's own JDK when it has one, else of the JDK that runs Gradle, on the
 * worker; the output goes to [target] and is returned.
 */
internal fun runJdkTool(worker: ProcessHandle, target: File, tool: String, vararg arguments: String): String {
    target.parentFile.mkdirs()
    val exe: String = if (isWindowsHost) "$tool.exe" else tool
    val own: File? = worker.info().command().map { File(it).parentFile?.resolve(exe) }.orElse(null)
    val found: File? = listOfNotNull(own, File(System.getProperty("java.home"), "bin/$exe")).firstOrNull { it.canExecute() }
    if (found == null) {
        target.writeText("no $tool found for pid ${worker.pid()}\n")
        return target.readText()
    }
    val process: Process = ProcessBuilder(listOf(found.path, worker.pid().toString()) + arguments)
        .redirectErrorStream(true)
        .redirectOutput(target)
        .start()
    if (!process.waitFor(30, TimeUnit.SECONDS)) process.destroyForcibly()
    return target.readText()
}
