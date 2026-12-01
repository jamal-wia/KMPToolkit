package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Pins the "caller really cancelled" branch of the bridge's `isActive` check through the real player: when the load
 * timeout fires, the video engine unwinds with a cancellation of its own that carries a video type, and the bridge must
 * not map it. Sentences: AudioPlayer.prepare "A load is bounded by loadTimeout" (the result is a timeout error) and
 * PlaybackEngine.load (a cancellation while the caller is still active is a failure; here the caller was cancelled).
 */
class BridgeTimeoutStaysTimeoutAdvB5Test {

    @Test
    fun `a load timeout stays a timeout through the bridge and the mapper is not called`() {
        val video = ScriptedVideoEngine()
        video.onLoad = {
            try {
                awaitCancellation()
            } catch (cancelled: CancellationException) {
                throw CancellationException("engine unwinds", VideoPlayerReleasedException())
            }
        }
        val mapperCalls = AtomicInteger()
        val player: AudioPlayer = createAudioPlayer(
            engine = bridgeOver(video, mapFailure = { cause: Throwable ->
                mapperCalls.incrementAndGet()
                Mapped(cause)
            }),
            config = AudioPlayerConfig(loadTimeout = 150.milliseconds),
        )
        try {
            runBlocking { withTimeout(10_000L) { player.prepare(AudioSource.Remote("https://example.test/slow.mp3")) } }
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state, "state after the timeout: $state")
            assertIs<AudioPlayerLoadTimeoutException>(state.cause, "cause ${state.cause}")
            assertEquals(0, mapperCalls.get(), "the mapper ran for a cancellation of the caller")
            val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
            var current: Throwable? = state.cause
            while (current != null && seen.add(current)) {
                assertEquals(false, current.javaClass.name.contains(".video."), "video type $current in the chain")
                current = current.cause
            }
        } finally {
            player.release()
        }
    }
}
