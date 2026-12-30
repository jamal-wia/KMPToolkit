package io.github.jamal_wia.kmptoolkit.uploader

import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Breaker review of SYNC-3 (ticket 7.0.0): tries to prove that the two-cell [WriteWatch] behaves differently from
 * the four-volatile + `AtomicReference` version it replaced (base 47722731).
 *
 * A seeded differential against a verbatim copy of the old logic, over every call order production can make
 * (`performMultipartUploadCapturing`: begin, startWriting, touch per chunk, finishWriting, answered; a failure
 * may stop the sequence anywhere; the watchdog's drop may land at any point, also before begin).
 */
class WriteWatchSync3BreakerR1Test {

    private class Clock(start: Long) {
        val nanos: MutableStateFlow<Long> = MutableStateFlow(start)
        fun advanceMillis(millis: Long) = nanos.update { it + millis * NANOS_PER_MILLI }
        val read: () -> Long = { nanos.value }
    }

    private class RecordingConnection : HttpURLConnection(URL("http://127.0.0.1:1/")) {
        val disconnects: MutableStateFlow<Int> = MutableStateFlow(0)
        override fun disconnect() {
            disconnects.update { it + 1 }
        }
        override fun usingProxy(): Boolean = false
        override fun connect() = Unit
    }

    /**
     * The pre-change logic, copied statement for statement from base 47722731 with `System.nanoTime()` replaced
     * by the same virtual clock. Used single-threaded only, so plain fields stand in for the volatiles.
     */
    private class OldWriteWatch(private val nanoTime: () -> Long) {
        private var connection: HttpURLConnection? = null
        private var writing: Boolean = false
        private var lastActivityNanos: Long = nanoTime()
        private var awaitingAnswer: Boolean = false
        private var awaitingSinceNanos: Long = 0L
        private var dropped: Boolean = false

        val wasDropped: Boolean get() = dropped

        fun begin(opened: HttpURLConnection) {
            connection = opened
            if (dropped) opened.disconnect()
        }

        fun startWriting() {
            lastActivityNanos = nanoTime()
            writing = true
        }

        fun touch() {
            lastActivityNanos = nanoTime()
        }

        fun finishWriting() {
            writing = false
            awaitingSinceNanos = nanoTime()
            awaitingAnswer = true
        }

        fun answered(): Boolean {
            awaitingAnswer = false
            return !dropped
        }

        fun drop() {
            dropped = true
            connection?.disconnect()
        }

        fun stalledFor(limitMillis: Int): Boolean =
            (writing && (nanoTime() - lastActivityNanos) / NANOS_PER_MILLI > limitMillis) ||
                (awaitingAnswer && (nanoTime() - awaitingSinceNanos) / NANOS_PER_MILLI > 2L * limitMillis)
    }

    private enum class Step { BEGIN, START, TOUCH, FINISH, ANSWERED }

    @Test
    fun `the cells answer exactly like the old volatiles over every production call order`() {
        val seed = 70_003L
        val random = Random(seed)
        repeat(4_000) { round ->
            val start: Long = random.nextLong(-1_000_000_000_000L, 1_000_000_000_000L) // nanoTime may be negative
            val clock = Clock(start)
            val old = OldWriteWatch(clock.read)
            val new = WriteWatch(nanoTime = clock.read)
            val oldConnection = RecordingConnection()
            val newConnection = RecordingConnection()
            val limit: Int = random.nextInt(1, 200)
            val touches: Int = random.nextInt(0, 6)
            val plan: List<Step> = listOf(Step.BEGIN, Step.START) + List(touches) { Step.TOUCH } + listOf(Step.FINISH, Step.ANSWERED)
            val stopAfter: Int = random.nextInt(0, plan.size + 1) // a failure may end the transfer anywhere
            val dropAt: Int = random.nextInt(-1, plan.size + 1) // -1: never dropped before the end
            val trace = StringBuilder("seed=$seed round=$round start=$start limit=$limit plan=$plan stopAfter=$stopAfter dropAt=$dropAt\n")

            fun compare(where: String) {
                assertEquals(old.stalledFor(limit), new.stalledFor(limit), "stalledFor differs $where\n$trace")
                assertEquals(old.wasDropped, new.wasDropped, "wasDropped differs $where\n$trace")
                assertEquals(
                    oldConnection.disconnects.value > 0,
                    newConnection.disconnects.value > 0,
                    "whether the connection was closed differs $where\n$trace",
                )
                assertTrue(newConnection.disconnects.value <= 1, "the new watch closed the connection twice $where\n$trace")
            }

            fun advance() {
                val millis: Long = when (random.nextInt(4)) {
                    0 -> 0L
                    1 -> limit.toLong() // exactly at a boundary
                    2 -> 2L * limit // exactly at the awaiting boundary
                    else -> random.nextLong(0L, 3L * limit + 2)
                }
                clock.advanceMillis(millis)
                trace.append("  +${millis}ms\n")
            }

            compare("at construction")
            plan.forEachIndexed { index, step ->
                if (index == dropAt) {
                    old.drop(); new.drop(); trace.append("  drop\n"); compare("after drop at $index")
                }
                if (index >= stopAfter) return@forEachIndexed
                advance()
                compare("before $step")
                when (step) {
                    Step.BEGIN -> { old.begin(oldConnection); new.begin(newConnection) }
                    Step.START -> { old.startWriting(); new.startWriting() }
                    Step.TOUCH -> { old.touch(); new.touch() }
                    Step.FINISH -> { old.finishWriting(); new.finishWriting() }
                    Step.ANSWERED -> assertEquals(old.answered(), new.answered(), "answered() differs\n$trace")
                }
                trace.append("  $step\n")
                compare("after $step")
                advance()
                compare("idle after $step")
            }
            // The watchdog's finally always drops at the end (stall, cancel, or the transfer returning).
            old.drop(); new.drop()
            compare("after the final drop")
        }
    }

    private companion object {
        const val NANOS_PER_MILLI: Long = 1_000_000L
    }
}
