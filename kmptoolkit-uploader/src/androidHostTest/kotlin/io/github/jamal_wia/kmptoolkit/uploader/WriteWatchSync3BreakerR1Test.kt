package io.github.jamal_wia.kmptoolkit.uploader

import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Breaker review of SYNC-3 (ticket 7.0.0): tries to prove that the two-cell [WriteWatch] behaves differently from
 * the four-volatile + `AtomicReference` version it replaced (base 47722731).
 *
 * 1. A seeded differential against a verbatim copy of the old logic, over every call order production can make
 *    (`performMultipartUploadCapturing`: begin, startWriting, touch per chunk, finishWriting, answered; a failure
 *    may stop the sequence anywhere; the watchdog's drop may land at any point, also before begin).
 * 2. The `answered()`/`drop()` handshake on two threads: a disconnect that finished before `answered()` started
 *    must make it return `false` (the "status cut short by the drop is always seen" guarantee).
 * 3. The watchdog reading a phase while the writer thread moves through the phases: no read may report a stall
 *    the writer never allowed (a torn or default-valued snapshot would).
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

    @Test
    fun `a disconnect that finished before answered started always makes answered false`() {
        val seed = 70_004
        repeat(3_000) { round ->
            val watch = WriteWatch(nanoTime = Clock(0L).read)
            val connection = RecordingConnection()
            watch.begin(connection)
            watch.startWriting()
            watch.finishWriting()
            val go = CompletableDeferred<Unit>()
            val (closedBefore: Boolean, answer: Boolean) = runBlocking {
                withTimeout(15_000L) {
                    val transfer = async(Dispatchers.Default) {
                        go.await()
                        val closed: Boolean = connection.disconnects.value > 0
                        closed to watch.answered()
                    }
                    val watchdog = async(Dispatchers.Default) { go.await(); watch.drop() }
                    go.complete(Unit)
                    listOf(transfer, watchdog).awaitAll()
                    transfer.await()
                }
            }
            assertFalse(
                closedBefore && answer,
                "round $round seed=$seed: the socket was closed by the drop before answered() ran, yet it reported an answer",
            )
            assertEquals(1, connection.disconnects.value, "round $round seed=$seed: the drop closes the connection once")
        }
    }

    @Test
    fun `the watchdog never reads a stall the writer did not allow while the phases change`() {
        val seed = 70_005
        // The clock starts far from zero and moves at most limit/4 per watch: any read built from a default 0
        // or from a field of another phase would compute a huge silence and report a stall.
        val limit = 1_000
        repeat(300) { round ->
            val clock = Clock(5_000_000_000_000L + round * 1_000_000L)
            val watch = WriteWatch(nanoTime = clock.read)
            val done = MutableStateFlow(false)
            val stalls = MutableStateFlow(0)
            runBlocking {
                withTimeout(15_000L) {
                    val reader = async(Dispatchers.Default) {
                        while (!done.value) {
                            if (watch.stalledFor(limit)) stalls.update { it + 1 }
                        }
                        if (watch.stalledFor(limit)) stalls.update { it + 1 }
                    }
                    val writer = async(Dispatchers.Default) {
                        watch.begin(RecordingConnection())
                        watch.startWriting()
                        repeat(200) { clock.advanceMillis(1); watch.touch() }
                        watch.finishWriting()
                        repeat(50) { clock.advanceMillis(1) }
                        assertTrue(watch.answered(), "round $round seed=$seed: nothing dropped")
                        done.value = true
                    }
                    listOf(reader, writer).awaitAll()
                }
            }
            assertEquals(0, stalls.value, "round $round seed=$seed: a stall was read while every silence stayed under the limit")
        }
    }

    private companion object {
        const val NANOS_PER_MILLI: Long = 1_000_000L
    }
}
