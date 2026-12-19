package io.github.jamal_wia.kmptoolkit.logging

import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Sinks that throw and re-enter. Plain JUnit on the
 * host; only custom sinks, never the platform sink. Every wait is bounded.
 */
class LoggerHostileSinkTest {

    private class CountingSink(val seen: AtomicInteger = AtomicInteger()) : LogSink {
        override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) {
            seen.incrementAndGet()
        }
    }

    @Test
    fun `a sink that logs back into its own logger ends in a StackOverflowError at the caller and never hangs`() {
        lateinit var logger: Logger
        val depth = AtomicInteger()
        logger = createLoggerFactory(
            sinks = listOf(LogSink { _, _, _, _ ->
                depth.incrementAndGet()
                logger.log(LogLevel.INFO, null) { "echo" }
            }),
        ).logger("tag")

        var overflow: Throwable? = null
        val worker = thread(isDaemon = true) {
            try {
                logger.log(LogLevel.INFO, null) { "first" }
            } catch (t: Throwable) {
                overflow = t
            }
        }
        worker.join(20_000)

        assertTrue(!worker.isAlive, "re-entrant sink hung")
        assertTrue(overflow is StackOverflowError, "re-entrancy neither overflowed nor returned: $overflow")
    }

    @Test
    fun `a re-entrancy guarded sink logs once and the other sinks see both events`() {
        lateinit var logger: Logger
        val guard = ThreadLocal.withInitial { false }
        val other = CountingSink()
        logger = createLoggerFactory(
            sinks = listOf(
                LogSink { _, _, message, _ ->
                    if (!guard.get() && message == "first") {
                        guard.set(true)
                        try {
                            logger.log(LogLevel.INFO, null) { "second" }
                        } finally {
                            guard.set(false)
                        }
                    }
                },
                other,
            ),
        ).logger("tag")

        logger.log(LogLevel.INFO, null) { "first" }

        assertEquals(2, other.seen.get())
    }

    @Test
    fun `several cancelling sinks rethrow one cancellation and still deliver to everyone`() {
        val last = CountingSink()
        val logger: Logger = createLoggerFactory(
            sinks = listOf(
                LogSink { _, _, _, _ -> throw CancellationException("first") },
                LogSink { _, _, _, _ -> throw CancellationException("second") },
                last,
            ),
        ).logger("tag")

        val thrown: CancellationException? = try {
            logger.log(LogLevel.INFO, null) { "m" }
            null
        } catch (e: CancellationException) {
            e
        }

        assertEquals("first", thrown?.message)
        assertEquals(1, last.seen.get())
    }

    @Test
    fun `a sink that rethrows an Error does not starve the sinks after it`() {
        val after = CountingSink()
        val logger: Logger = createLoggerFactory(
            sinks = listOf(LogSink { _, _, _, _ -> throw AssertionError("sink assertion") }, after),
        ).logger("tag")

        runCatching { logger.log(LogLevel.INFO, null) { "m" } }

        assertEquals(1, after.seen.get(), "a sink after one that threw an Error never saw the event")
    }

    @Test
    fun `a sink that throws NotImplementedError does not crash the caller`() {
        val logger: Logger = createLoggerFactory(
            sinks = listOf(LogSink { _, _, _, _ -> TODO("sink not written yet") }),
        ).logger("tag")

        logger.log(LogLevel.INFO, null) { "m" }
    }
}
