package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.io.InputStream
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adversarial round 2, unit B, character lifecycle-chaos. AudioPlayer.prepare KDoc: "A load is bounded by
 * [AudioPlayerConfig.loadTimeout] ... A source that has not settled by then is abandoned ... the call itself returns
 * normally ... The same bound applies to every engine on every platform." An asset whose class loader hands out a URL
 * that is slow to read (a plugin or network class loader) must end in the timeout error through the vlcj audio player
 * too. The vlcj video engine copies a non-file asset to a temporary file inside `withContext(Dispatchers.IO)` in
 * `VlcjVideoEngine.resolveMedia` (frozen code); `withContext` does not return until its blocking block does, so neither
 * the caller's cancellation nor the load timeout takes effect while the stream is slow.
 */
class VlcSlowAssetSuspectsAdvB2Test {

    private class SlowLoader(val entered: CountDownLatch, val gate: CountDownLatch) : ClassLoader(null) {
        private val handler: URLStreamHandler = object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = object : URLConnection(url) {
                override fun connect() = Unit
                override fun getInputStream(): InputStream = object : InputStream() {
                    override fun read(): Int {
                        entered.countDown()
                        var tries = 0
                        while (tries++ < 3) {
                            try {
                                if (gate.await(BOUND_MS, TimeUnit.MILLISECONDS)) break
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                break
                            }
                        }
                        return -1
                    }
                }
            }
        }

        override fun getResource(name: String): URL? =
            if (name.endsWith("slow.mp3")) URL(null, "kmptb2://assets/$name", handler) else null
    }

    @Test
    fun `a slow asset stream still ends in the load timeout error`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val player: AudioPlayer = createVlcjAudioPlayer(
            config = AudioPlayerConfig(loadTimeout = 400.milliseconds),
            classLoader = SlowLoader(entered, gate),
        )
        var returned = false
        try {
            runBlocking {
                val job: Job = launch(Dispatchers.Default) { player.prepare(AudioSource.Asset("slow.mp3")) }
                assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS), "the stream was never read")
                returned = withTimeoutOrNull(PROMPT_MS) { job.join(); true } ?: false
            }
        } finally {
            gate.countDown()
        }
        val state: PlayerState = player.stateFlow.value
        player.release()
        assertTrue(returned, "prepare did not return within $PROMPT_MS ms although loadTimeout is 400 ms")
        assertIs<PlayerState.Error>(state, "$state")
        assertIs<AudioPlayerLoadTimeoutException>(state.cause, "${state.cause}")
    }

    private companion object {
        const val BOUND_MS: Long = 10_000L
        const val PROMPT_MS: Long = 4_000L
    }
}
