package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * Diagnostic only, never a verdict: when [guard]ed work has not ended after [DUMP_AFTER_MILLIS], writes the stack of every
 * thread of this JVM to a file next to the hs_err files. A JVM wedged in libVLC answers neither jstack nor jcmd, so the
 * test process has to write the evidence itself. The work is left running; the test keeps its own hang bound.
 */
internal object HangDump {
    private const val DUMP_AFTER_MILLIS: Long = 90_000L

    fun <T> guard(label: String, block: () -> T): T {
        val ended = CountDownLatch(1)
        val watcher = Thread({
            if (!ended.await(DUMP_AFTER_MILLIS, TimeUnit.MILLISECONDS)) write(label)
        }, "kmptoolkit-test-hang-dump")
        watcher.isDaemon = true
        watcher.start()
        try {
            return block()
        } finally {
            ended.countDown()
        }
    }

    private fun write(label: String) {
        val directory = File(System.getProperty("kmptoolkit.test.hsErrDir") ?: System.getProperty("java.io.tmpdir"))
        directory.mkdirs()
        val file = File(directory, "hang-dump-${ProcessHandle.current().pid()}-${System.nanoTime()}.txt")
        val text = StringBuilder("guarded work still running after $DUMP_AFTER_MILLIS ms: $label\n\n")
        for ((thread, frames) in Thread.getAllStackTraces()) {
            text.append("\"${thread.name}\" daemon=${thread.isDaemon} state=${thread.state}\n")
            frames.forEach { text.append("    at $it\n") }
            text.append("\n")
        }
        file.writeText(text.toString())
    }

    /** The same guard for a whole test, for a class that declares it as a rule (a JUnit 4 rule field of type TestRule). */
    fun rule(): TestRule = TestRule { base: Statement, description: Description ->
        object : Statement() {
            override fun evaluate() = guard(description.displayName) { base.evaluate() }
        }
    }
}
