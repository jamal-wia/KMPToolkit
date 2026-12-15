package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 1, unit B, character catalogue. Platform notes, behaviour table, "JVM exit": the engine's own
 * threads are daemons, so a player that was created, used for a failed load and released never keeps a JVM alive.
 * Control: the checker does flag a non-daemon thread of the same name family.
 */
class VlcDaemonThreadsAdvB1Test {

    private fun ownedNonDaemons(): List<String> = Thread.getAllStackTraces().keys
        .filter { it.isAlive && !it.isDaemon && (it.name.contains("kmptoolkit") || it.name.contains("vlcj")) }
        .map { it.name }

    @Test
    fun `threads started by a created used and released player are daemons`() {
        val release = CountDownLatch(1)
        val control = Thread({ release.await(HANG_MS, TimeUnit.MILLISECONDS) }, "kmptoolkit-control-nondaemon")
        control.isDaemon = false
        control.start()
        try {
            assertEquals(listOf("kmptoolkit-control-nondaemon"), ownedNonDaemons(), "control: the checker sees a non-daemon")
        } finally {
            release.countDown()
            control.join(HANG_MS)
        }
        val before: Set<String> = ownedNonDaemons().toSet()

        val player: AudioPlayer = createVlcjAudioPlayer()
        try {
            runBlocking { withTimeout(HANG_MS) { player.prepare(AudioSource.File("/nonexistent/kmptoolkit/b1-daemon.mp3")) } }
            // A local address nothing listens on: the answer is a refused connection at once. A real host name (example.invalid) sent real libVLC
            // through DNS, TLS and the network stack of the machine, and a test JVM wedged there on a loaded Windows PC.
            runBlocking { withTimeout(HANG_MS) { player.prepare(AudioSource.Remote("http://127.0.0.1:1/b1.mp3")) } }
        } finally {
            player.release()
        }
        val added: List<String> = ownedNonDaemons().filterNot { it in before }
        assertTrue(added.isEmpty(), "non-daemon threads left behind: $added")
    }
}
