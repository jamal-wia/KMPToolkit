package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 1, unit B, character catalogue. Platform notes, "Threading": the teardown thread of an engine is
 * "gone after 5 s idle", and "Known limits" promise no growth otherwise. A hundred create, failed prepare, release
 * cycles must leave the number of the engine's threads at the level it had before, within a bounded wait (observed
 * value, not a sleep). Control: the count did rise while the players were alive or idle.
 */
class VlcChurnThreadsAdvB1Test {

    private fun engineThreads(): Set<Thread> = Thread.getAllStackTraces().keys.filterTo(mutableSetOf()) {
        it.isAlive && it.name.startsWith("kmptoolkit-vlcj")
    }

    // Judged by thread identity, not by a count: engine threads of an earlier test class die while this churn starts
    // its own, so a count can show no rise (or no fall) whatever this churn did.
    @Test
    fun `churned players leave no engine threads behind once idle`() {
        val before: Set<Thread> = engineThreads()
        val started: MutableSet<Thread> = mutableSetOf()
        // A loopback server that refuses the clip at once: the load fails as fast as libVLC can ask. A port nobody listens
        // on costs Windows about two seconds per connection attempt (eight per load), and a real host name (example.invalid)
        // sent real libVLC through DNS, TLS and the network stack of the machine, where a test JVM wedged.
        val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange -> exchange.sendResponseHeaders(404, -1L); exchange.close() }
        server.start()
        try {
            // The address actually bound (IPv6 where the JVM prefers it); URI brackets such a host.
            val url: String = URI("http", null, server.address.address.hostAddress, server.address.port, "/b1-churn.mp3", null, null).toString()
            repeat(CYCLES) {
                val player: AudioPlayer = createVlcjAudioPlayer()
                runBlocking { withTimeout(HANG_MS) { player.prepare(AudioSource.Remote(url)) } }
                player.release()
                started += engineThreads() - before
            }
        } finally {
            server.stop(0)
        }
        assertTrue(started.isNotEmpty(), "control: the churn did start engine threads (before=${before.size})")
        val step = CountDownLatch(1)
        var left: Set<Thread> = engineThreads() - before
        repeat((SETTLE_BOUND_MS / STEP_MS).toInt()) {
            if (left.isEmpty()) return@repeat
            step.await(STEP_MS, TimeUnit.MILLISECONDS)
            left = engineThreads() - before
        }
        assertTrue(left.isEmpty(), "engine threads the churn started are still alive: ${left.map { it.name }} (started ${started.size})")
    }

    private companion object {
        const val CYCLES: Int = 100
        const val SETTLE_BOUND_MS: Long = 30_000L
        const val STEP_MS: Long = 200L
    }
}
