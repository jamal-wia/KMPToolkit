package io.github.jamal_wia.kmptoolkit.uploader

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit Q round 4 breaker (translation-equivalence, plan rows U-1/U-2 of `WriteWatch`), written to run unchanged against
 * the pre-7.0.0 `AtomicReference` + `@Volatile dropped` handshake (57be4132) and the 7.0.0 `link` cell.
 *
 * Contract (KDoc of `WriteWatch.begin` and `drop`): "a drop that landed before the connection was published (a cancel
 * during connect) still applies": whichever of `begin` and `drop` runs first, once both have returned the connection was
 * disconnected, and the watch reports it was dropped. The handshake never runs `equals` or `hashCode` of the connection.
 */
class WriteWatchHandshakeQBreakerR4Test {

    private class CountingConnection(private val hostile: Boolean) : HttpURLConnection(URL("http://127.0.0.1:1/")) {
        val disconnects: AtomicInteger = AtomicInteger(0)

        override fun disconnect() {
            disconnects.incrementAndGet()
        }

        override fun usingProxy(): Boolean = false

        override fun connect() = Unit

        override fun equals(other: Any?): Boolean = if (hostile) throw IllegalStateException("equals of a connection") else super.equals(other)

        override fun hashCode(): Int = if (hostile) throw IllegalStateException("hashCode of a connection") else super.hashCode()
    }

    @Test
    fun aBeginRacingADropNeverLeavesTheConnectionConnected() {
        val seed = 20_261_127L
        val rounds = 3_000
        val missed: CopyOnWriteArrayList<Int> = CopyOnWriteArrayList()
        val gate = AtomicInteger(-1)
        val arrivedA = AtomicInteger(-1)
        val arrivedB = AtomicInteger(-1)
        var watch: WriteWatch = WriteWatch()
        var connection: CountingConnection = CountingConnection(hostile = true)
        // timing-hygiene-ignore: TH2 bound of a spin barrier between real threads, not a wait for the code under test
        val deadline: Long = System.nanoTime() + 60_000_000_000L
        val a: Thread = thread(name = "q4-begin") {
            for (round in 0 until rounds) {
                // timing-hygiene-ignore: TH2 bound of a spin barrier between real threads, not a wait for the code under test
                while (gate.get() < round) if (System.nanoTime() > deadline) return@thread
                watch.begin(connection)
                arrivedA.set(round)
            }
        }
        val b: Thread = thread(name = "q4-drop") {
            for (round in 0 until rounds) {
                // timing-hygiene-ignore: TH2 bound of a spin barrier between real threads, not a wait for the code under test
                while (gate.get() < round) if (System.nanoTime() > deadline) return@thread
                watch.drop()
                arrivedB.set(round)
            }
        }
        for (round in 0 until rounds) {
            watch = WriteWatch()
            connection = CountingConnection(hostile = true)
            gate.set(round)
            while (arrivedA.get() < round || arrivedB.get() < round) {
                // timing-hygiene-ignore: TH2 bound of a spin barrier between real threads, not a wait for the code under test
                if (System.nanoTime() > deadline) break
            }
            if (connection.disconnects.get() < 1) missed += round
            assertTrue(watch.wasDropped, "seed=$seed round=$round: the watch lost the drop")
        }
        a.join(10_000)
        b.join(10_000)
        assertEquals(Thread.State.TERMINATED, a.state, "begin thread hung")
        assertEquals(Thread.State.TERMINATED, b.state, "drop thread hung")
        assertTrue(arrivedA.get() == rounds - 1 && arrivedB.get() == rounds - 1, "control: every round ran (a=${arrivedA.get()} b=${arrivedB.get()})")
        assertTrue(missed.isEmpty(), "seed=$seed: ${missed.size} rounds left the connection connected, first at ${missed.firstOrNull()}")
    }

    @Test
    fun aDropBeforeAndAfterBeginDisconnectsTheConnectionWithoutAskingItAnything() {
        val early = WriteWatch()
        val first = CountingConnection(hostile = true)
        early.drop()
        early.begin(first)
        assertEquals(1, first.disconnects.get(), "a drop that landed before begin applies at begin")
        assertTrue(early.wasDropped)

        val late = WriteWatch()
        val second = CountingConnection(hostile = true)
        late.begin(second)
        assertEquals(0, second.disconnects.get(), "control: a published connection is not disconnected without a drop")
        assertFalse(late.wasDropped, "control: not dropped yet")
        late.drop()
        assertTrue(second.disconnects.get() >= 1, "a drop after begin reaches the connection")
        assertTrue(late.wasDropped)
        assertFalse(late.answered(), "a status read after the drop is no answer")
    }
}
