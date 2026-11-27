package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Adversarial round 6, unit B, character lifecycle-chaos: a video engine whose teardown throws, driven by the real
 * player over the bridge. A player outliving a broken engine must still end released.
 *
 * Sentences checked: AudioPlayer "release is idempotent ... a second (or tenth) time does nothing at all and never
 * throws", "After release the state is Idle", "prepare after release reports Error holding
 * AudioPlayerReleasedException"; PlaybackEngine.release "If a method throws anyway ... release() leaves the player
 * Idle and disposed, then rethrows"; dispose "Called exactly once".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BridgePlayerThrowingTeardownAdvB6Test {

    private class BrokenTeardown(
        val inner: ScriptedVideoEngine,
        val releaseThrows: Boolean,
        val disposeThrows: Boolean,
    ) : VideoPlaybackEngine by inner {
        override fun release() {
            inner.release()
            if (releaseThrows) throw IllegalStateException("release broke")
        }

        override fun dispose() {
            inner.dispose()
            if (disposeThrows) throw IllegalStateException("dispose broke")
        }
    }

    private fun TestScope.playerOver(video: VideoPlaybackEngine): AudioPlayer = createAudioPlayer(
        engine = bridgeOver(video),
        config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
        coroutineContext = StandardTestDispatcher(testScheduler),
    )

    private fun runCase(releaseThrows: Boolean, disposeThrows: Boolean) = runTest {
        val scripted = ScriptedVideoEngine()
        val player: AudioPlayer = playerOver(BrokenTeardown(scripted, releaseThrows, disposeThrows))
        player.prepare(AudioSource.Remote("https://example.test/a.mp3"))
        runCurrent()
        assertIs<PlayerState.Ready>(player.stateFlow.value)
        val label = "releaseThrows=$releaseThrows disposeThrows=$disposeThrows"

        // The first release may rethrow (documented); whatever it does, the player is released afterwards.
        runCatching { player.release() }
        runCurrent()
        assertEquals(PlayerState.Idle, player.stateFlow.value, "$label: state after release")
        assertEquals(1, scripted.disposeCount.get(), "$label: dispose count after the first release")

        // Idempotent: nothing at all, never throws.
        player.release()
        player.release()
        runCurrent()
        assertEquals(1, scripted.disposeCount.get(), "$label: dispose forwarded again by a later release")

        val loads: Int = scripted.loaded.size
        player.prepare(AudioSource.Remote("https://example.test/b.mp3"))
        runCurrent()
        val state: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Error>(state, "$label: prepare after release")
        assertIs<AudioPlayerReleasedException>(state.cause, "$label: prepare after release")
        assertEquals(loads, scripted.loaded.size, "$label: a released player reached the engine")
    }

    @Test
    fun `control - a sound engine releases cleanly`() = runCase(releaseThrows = false, disposeThrows = false)

    @Test
    fun `an engine whose release throws still leaves a released player and one dispose`() =
        runCase(releaseThrows = true, disposeThrows = false)

    @Test
    fun `an engine whose dispose throws still leaves a released player and one dispose`() =
        runCase(releaseThrows = false, disposeThrows = true)

    @Test
    fun `an engine whose release and dispose both throw still leaves a released player and one dispose`() =
        runCase(releaseThrows = true, disposeThrows = true)
}
