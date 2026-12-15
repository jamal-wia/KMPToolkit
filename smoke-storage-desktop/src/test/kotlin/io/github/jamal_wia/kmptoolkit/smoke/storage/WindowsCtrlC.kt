package io.github.jamal_wia.kmptoolkit.smoke.storage

import java.io.BufferedReader
import java.io.File
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * How a Windows host asks a console JVM to end from outside and lets its shutdown hooks run (`Process.destroy` is
 * `TerminateProcess` there): a PowerShell helper starts [mainClass] in a console of its own, and on [interrupt] attaches
 * to that console and raises Ctrl+C in it, as a user at that console does. No signal reaches the test JVM.
 */
internal class WindowsCtrlCChild(
    private val mainClass: String,
    private val arguments: List<String>,
    private val standardOutput: File,
) : AutoCloseable {

    private val errors: File = File(standardOutput.path + ".helper")

    private val helper: Process = ProcessBuilder(
        "powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand",
        Base64.getEncoder().encodeToString(SCRIPT.toByteArray(Charsets.UTF_16LE)),
    ).apply {
        val environment: MutableMap<String, String> = environment()
        environment["CLASSPATH"] = System.getProperty("java.class.path")
        environment["SMOKE_JAVA"] = File(File(System.getProperty("java.home"), "bin"), "java.exe").path
        environment["SMOKE_ARGUMENTS"] = (listOf(mainClass) + arguments).joinToString(" ") { "\"$it\"" }
        environment["SMOKE_OUT"] = standardOutput.path
        redirectError(errors)
    }.start()

    private val answers: BufferedReader = helper.inputStream.bufferedReader()
    private var childId: Long? = null

    /** Waits (bounded) until the child has printed `ready`. */
    fun awaitReady(boundSeconds: Long) {
        childId = line(boundSeconds)?.removePrefix("pid ")?.toLongOrNull()
        check(childId != null) { "the helper did not start the child: ${errors.readText()}" }
        check(line(boundSeconds) == "ready") { "the child did not become ready: ${standardOutput.takeIf { it.exists() }?.readText()}" }
    }

    /** Raises Ctrl+C in the child's console and returns the exit code it ended with. */
    fun interrupt(boundSeconds: Long): Int {
        helper.outputStream.write("stop\n".toByteArray())
        helper.outputStream.flush()
        check(helper.waitFor(boundSeconds, TimeUnit.SECONDS)) { "the child did not end after Ctrl+C" }
        return helper.exitValue()
    }

    private fun line(boundSeconds: Long): String? =
        CompletableFuture.supplyAsync { answers.readLine() }.get(boundSeconds, TimeUnit.SECONDS)

    override fun close() {
        childId?.let { id: Long -> ProcessHandle.of(id).ifPresent { it.destroyForcibly() } }
        helper.destroyForcibly()
    }

    private companion object {
        val SCRIPT: String = """
            ${"$"}ErrorActionPreference = 'Stop'
            Add-Type -Name Console -Namespace Smoke -MemberDefinition @'
            [DllImport("kernel32.dll")] public static extern bool FreeConsole();
            [DllImport("kernel32.dll")] public static extern bool AttachConsole(uint id);
            [DllImport("kernel32.dll")] public static extern bool SetConsoleCtrlHandler(System.IntPtr handler, bool add);
            [DllImport("kernel32.dll")] public static extern bool GenerateConsoleCtrlEvent(uint type, uint group);
            '@
            # A process started by a service or over ssh can inherit "ignore Ctrl+C"; the child must not.
            [void][Smoke.Console]::SetConsoleCtrlHandler([IntPtr]::Zero, ${"$"}false)
            ${"$"}out = ${"$"}env:SMOKE_OUT
            ${"$"}child = Start-Process -FilePath ${"$"}env:SMOKE_JAVA -ArgumentList ${"$"}env:SMOKE_ARGUMENTS -RedirectStandardOutput ${"$"}out -RedirectStandardError "${"$"}out.err" -WindowStyle Hidden -PassThru
            ${"$"}null = ${"$"}child.Handle
            [Console]::Out.WriteLine("pid " + ${"$"}child.Id)
            while (-not ((Test-Path ${"$"}out) -and ((Get-Content ${"$"}out -TotalCount 1) -eq 'ready'))) {
                if (${"$"}child.HasExited) { exit 90 }
                Start-Sleep -Milliseconds 50
            }
            [Console]::Out.WriteLine('ready')
            [void][Console]::In.ReadLine()
            [void][Smoke.Console]::FreeConsole()
            if (-not [Smoke.Console]::AttachConsole(${"$"}child.Id)) { exit 91 }
            [void][Smoke.Console]::SetConsoleCtrlHandler([IntPtr]::Zero, ${"$"}true)
            if (-not [Smoke.Console]::GenerateConsoleCtrlEvent(0, 0)) { exit 92 }
            ${"$"}child.WaitForExit()
            exit ${"$"}child.ExitCode
        """.trimIndent()
    }
}
