package io.github.jamal_wia.kmptoolkit.uploader

import java.net.HttpURLConnection
import java.net.URL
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
 * The phase and link logic of [WriteWatch] on a virtual clock, derived from its contract: silence counts as a
 * stall only while the body is written (limit) or while the answer is awaited (twice the limit), a drop reaches
 * the connection whichever of `begin` and `drop` comes first, and a drop is never lost or applied twice.
 */
class WriteWatchTest {

    private class Clock {
        val nanos: MutableStateFlow<Long> = MutableStateFlow(0L)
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

    private fun newWatch(clock: Clock): WriteWatch = WriteWatch(nanoTime = clock.read)

    @Test
    fun `no stall while connecting however long it takes`() {
        val clock = Clock()
        val watch = newWatch(clock)
        watch.begin(RecordingConnection())
        clock.advanceMillis(10_000)
        assertFalse(watch.stalledFor(50), "the connect runs under the connect timeout, not the inactivity limit")
    }

    @Test
    fun `a stall after the limit of silence while writing and not before`() {
        val clock = Clock()
        val watch = newWatch(clock)
        watch.startWriting()
        clock.advanceMillis(50)
        assertFalse(watch.stalledFor(50), "exactly the limit is not yet a stall")
        clock.advanceMillis(1)
        assertTrue(watch.stalledFor(50), "more than the limit of silence is a stall")
    }

    @Test
    fun `touch resets the silence clock`() {
        val clock = Clock()
        val watch = newWatch(clock)
        watch.startWriting()
        clock.advanceMillis(40)
        watch.touch()
        clock.advanceMillis(40)
        assertFalse(watch.stalledFor(50), "80 ms since start but only 40 ms since the last chunk")
        clock.advanceMillis(11)
        assertTrue(watch.stalledFor(50), "51 ms since the last chunk")
    }

    @Test
    fun `awaiting the answer stalls only after twice the limit`() {
        val clock = Clock()
        val watch = newWatch(clock)
        watch.startWriting()
        watch.finishWriting()
        clock.advanceMillis(100)
        assertFalse(watch.stalledFor(50), "twice the limit exactly is not yet a stall")
        clock.advanceMillis(1)
        assertTrue(watch.stalledFor(50), "more than twice the limit awaiting the answer is a stall")
    }

    @Test
    fun `the write clock does not run once the body is finished`() {
        val clock = Clock()
        val watch = newWatch(clock)
        watch.startWriting()
        clock.advanceMillis(30)
        watch.finishWriting()
        clock.advanceMillis(60)
        assertFalse(watch.stalledFor(50), "60 ms awaiting the answer is below twice the limit; the old write clock must not count")
    }

    @Test
    fun `answered ends the awaiting clock`() {
        val clock = Clock()
        val watch = newWatch(clock)
        watch.startWriting()
        watch.finishWriting()
        assertTrue(watch.answered(), "no drop happened")
        clock.advanceMillis(10_000)
        assertFalse(watch.stalledFor(50), "after the answer nothing is watched")
    }

    @Test
    fun `a drop before begin disconnects at begin`() {
        val watch = newWatch(Clock())
        val connection = RecordingConnection()
        watch.drop()
        assertTrue(watch.wasDropped)
        assertEquals(0, connection.disconnects.value, "nothing to disconnect yet")
        watch.begin(connection)
        assertEquals(1, connection.disconnects.value, "a cancel during connect still closes the late connection")
    }

    @Test
    fun `a drop after begin disconnects the connection`() {
        val watch = newWatch(Clock())
        val connection = RecordingConnection()
        watch.begin(connection)
        assertFalse(watch.wasDropped)
        watch.drop()
        assertTrue(watch.wasDropped)
        assertEquals(1, connection.disconnects.value)
    }

    @Test
    fun `answered after a drop is false`() {
        val watch = newWatch(Clock())
        watch.begin(RecordingConnection())
        watch.startWriting()
        watch.finishWriting()
        watch.drop()
        assertFalse(watch.answered(), "a status cut short by the drop must be seen as dropped")
    }

    @Test
    fun `a second drop is harmless`() {
        val watch = newWatch(Clock())
        val connection = RecordingConnection()
        watch.begin(connection)
        watch.drop()
        watch.drop()
        assertEquals(1, connection.disconnects.value, "the connection is closed once")
        assertTrue(watch.wasDropped)
    }

    @Test
    fun `begin and drop racing from two threads always disconnect exactly once`() {
        val seed = 20261126
        repeat(500) { round ->
            val watch = newWatch(Clock())
            val connection = RecordingConnection()
            val go = CompletableDeferred<Unit>()
            runBlocking {
                withTimeout(15_000L) {
                    val both = listOf(
                        async(Dispatchers.Default) { go.await(); watch.begin(connection) },
                        async(Dispatchers.Default) { go.await(); watch.drop() },
                    )
                    go.complete(Unit)
                    both.awaitAll()
                }
            }
            assertEquals(1, connection.disconnects.value, "round $round seed=$seed: the connection must be closed once, never lost or twice")
            assertTrue(watch.wasDropped, "round $round seed=$seed")
        }
    }

    private companion object {
        const val NANOS_PER_MILLI: Long = 1_000_000L
    }
}
