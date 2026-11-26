package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import com.sun.net.httpserver.HttpServer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A local server that accepts and never answers: the engine has no ready timer of its own (plan 2.6), so the common
 * `loadTimeout` is what ends the load. The test stops the server in its teardown, so OpenJFX's locator thread ends too.
 */
class JavaFxAudioLoadTimeoutRealMediaTest {

    @BeforeTest
    fun setUp() = assumeJavaFxMedia()

    @Test
    fun `a server that never answers ends the load by the common time out`() {
        // low-level-sync: blocking-thread - the handler runs on the HttpServer's own blocking thread, which cannot suspend.
        val hold = CountDownLatch(1)
        val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        // The handler never responds; the latch releases its thread at teardown.
        server.createContext("/") { _ -> hold.await() }
        server.start()
        val player: AudioPlayer = createJavaFxAudioPlayer(AudioPlayerConfig(loadTimeout = 2.seconds))
        try {
            val url = "http://127.0.0.1:${server.address.port}/silent.mp3"
            val state: PlayerState = player.prepareBlocking(AudioSource.Remote(url))
            assertIs<PlayerState.Error>(state, "state $state")
            val cause: Throwable = state.cause
            assertIs<AudioPlayerLoadTimeoutException>(cause)
            assertEquals(2.seconds, cause.timeout)
        } finally {
            player.release()
            hold.countDown()
            server.stop(0)
        }
    }
}
