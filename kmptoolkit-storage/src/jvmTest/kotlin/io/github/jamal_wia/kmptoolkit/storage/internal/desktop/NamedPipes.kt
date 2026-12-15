package io.github.jamal_wia.kmptoolkit.storage.internal.desktop

import io.github.jamal_wia.kmptoolkit.testsupport.PathSyntax
import io.github.jamal_wia.kmptoolkit.testsupport.TestHost
import java.io.File
import java.io.RandomAccessFile
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertFalse
import kotlinx.coroutines.runBlocking

/**
 * Helpers for the tests that put a named pipe where a store opens a file. Opening a pipe for reading or writing blocks in
 * `open(2)` until a peer appears, which no coroutine timeout or cancellation can end, so a call that meets one is run on
 * its own thread with a hang bound and freed by opening the pipe itself when the bound passes.
 */
internal object NamedPipes {

    /** The hang bound: a hang detector, never a timing assertion (the stores answer a pipe in milliseconds). */
    const val HANG_BOUND_MS: Long = 30_000L

    /**
     * Puts a special file (neither a regular file, a directory nor a link) at [file]: a named pipe made with `mkfifo`
     * on POSIX. Windows has no named pipes in a directory, so there it is a Unix domain socket file, bound at a short
     * path (the address is limited to about 100 bytes) and moved into place.
     */
    fun createSpecialFile(file: File) {
        if (TestHost.pathSyntax == PathSyntax.WINDOWS) {
            val short: File = Files.createTempDirectory("k").toFile()
            val socket = File(short, "s")
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { it.bind(UnixDomainSocketAddress.of(socket.toPath())) }
            Files.move(socket.toPath(), file.toPath())
            short.delete()
        } else {
            val process: Process = ProcessBuilder("mkfifo", file.path).redirectErrorStream(true).start()
            val finished: Boolean = process.waitFor(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
            if (!finished) process.destroyForcibly()
            check(finished && process.exitValue() == 0) { "mkfifo failed for $file" }
        }
        check(Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) && !file.isFile) { "no special file at $file" }
    }

    /**
     * The target of a link that must not be read as a store or lock file: the device [posixDevice] on POSIX. A Windows
     * link cannot point at a device, so there it is a special file of its own in [directory].
     */
    fun deviceTarget(posixDevice: String, directory: File): Path {
        if (TestHost.pathSyntax == PathSyntax.WINDOWS) {
            // path-hygiene-ignore: PH3 posixDevice is a fixed POSIX /dev path, never a path of this host
            val special = File(directory, "special-target-" + posixDevice.substringAfterLast('/'))
            if (!Files.exists(special.toPath(), LinkOption.NOFOLLOW_LINKS)) createSpecialFile(special)
            return special.toPath()
        }
        val device = File(posixDevice)
        check(device.exists() && !device.isFile) { "no device at $posixDevice" }
        return device.toPath()
    }

    /**
     * Runs [call] on its own thread and returns its answer; fails the test when it does not answer within [HANG_BOUND_MS]
     * (naming the frame it is blocked in), after freeing it by opening every pipe of [pipes] read-write.
     */
    fun <T> answersWithinBound(label: String, pipes: List<File>, call: suspend () -> T): T {
        val answer = AtomicReference<Result<T>>()
        val worker = Thread({ answer.set(runCatching { runBlocking { call() } }) }, "named-pipe-call-$label").apply { isDaemon = true }
        worker.start()
        worker.join(HANG_BOUND_MS)
        val hung: Boolean = worker.isAlive
        val stack: String = if (!hung) "" else worker.stackTrace.take(STACK_FRAMES)
            .joinToString(" <- ") { frame: StackTraceElement -> "${frame.className.substringAfterLast('.')}.${frame.methodName}" }
        if (hung) {
            for (pipe: File in pipes) runCatching { RandomAccessFile(pipe, "rw").use { worker.join(HANG_BOUND_MS) } }
        }
        assertFalse(hung, "$label: the call did not answer within ${HANG_BOUND_MS / 1000} s; blocked at: $stack")
        return answer.get().getOrThrow()
    }

    private const val STACK_FRAMES: Int = 8
}
