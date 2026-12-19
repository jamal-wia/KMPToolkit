package io.github.jamal_wia.kmptoolkit.uploader

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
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
