package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Adversarial round 6, unit B, character lifecycle-chaos: the real player over the bridge over the video fake, with an
 * immediate collector that calls `release()` from inside the very write that woke it, for each kind of event the video
 * engine can report (completion, failure after load, stall).
 *
 * Sentences checked: AudioPlayer "release is idempotent", "After release the state is Idle", "[prepare] after release
 * reports Error holding AudioPlayerReleasedException"; PlaybackEngine.dispose "Called exactly once ... after the last
 * release; nothing is called afterwards"; EngineAudioPlayer "A collector that calls back" (the call is never undone).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BridgePlayerReleaseFromCallbackAdvB6Test {

    private fun TestScope.playerOver(video: FakeVideoPlaybackEngine): AudioPlayer = createAudioPlayer(
        engine = bridgeOver(video),
        config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
        coroutineContext = StandardTestDispatcher(testScheduler),
    )

    private suspend fun TestScope.prepared(player: AudioPlayer) {
        player.prepare(AudioSource.Remote("https://example.test/a.mp3"))
        runCurrent()
        assertIs<PlayerState.Ready>(player.stateFlow.value)
        player.play()
        runCurrent()
        assertIs<PlayerState.Playing>(player.stateFlow.value)
    }

    private fun assertReleasedOnce(player: AudioPlayer, video: FakeVideoPlaybackEngine, what: String) {
        assertEquals(1, video.disposeCount, "$what: dispose count")
        assertTrue(video.releaseCount >= 1, "$what: the engine was never released")
        assertFalse(video.hasListener, "$what: the video engine still holds a listener after the player released")
        assertEquals(PlayerState.Idle, player.stateFlow.value, "$what: state after release")
    }

    @Test
    fun `a collector that releases inside the Completed write leaves one dispose`() = runTest {
        val video = FakeVideoPlaybackEngine(durationMs = 2_000L)
        val player: AudioPlayer = playerOver(video)
        val collector = launch(Dispatchers.Unconfined) {
            player.stateFlow.collect { state: PlayerState -> if (state is PlayerState.Completed) player.release() }
        }
        prepared(player)
        video.completePlayback()
        runCurrent()
        assertReleasedOnce(player, video, "completed")
        collector.cancel()
    }

    @Test
    fun `a collector that releases inside the Error write after load leaves one dispose`() = runTest {
        val video = FakeVideoPlaybackEngine()
        val player: AudioPlayer = playerOver(video)
        val collector = launch(Dispatchers.Unconfined) {
            player.stateFlow.collect { state: PlayerState -> if (state is PlayerState.Error) player.release() }
        }
        prepared(player)
        video.failPlayback(IllegalStateException("decoder died"))
        runCurrent()
        assertReleasedOnce(player, video, "failed")
        collector.cancel()
    }

    @Test
    fun `a collector that releases inside the stall write leaves one dispose`() = runTest {
        val video = FakeVideoPlaybackEngine()
        val player: AudioPlayer = playerOver(video)
        val collector = launch(Dispatchers.Unconfined) {
            player.isBufferingFlow.collect { buffering: Boolean -> if (buffering) player.release() }
        }
        prepared(player)
        video.reportBuffering(true)
        runCurrent()
        assertReleasedOnce(player, video, "stall")
        collector.cancel()
    }

    @Test
    fun `after a release from a callback a late report and a new prepare change nothing`() = runTest {
        val video = FakeVideoPlaybackEngine()
        val player: AudioPlayer = playerOver(video)
        val collector = launch(Dispatchers.Unconfined) {
            player.stateFlow.collect { state: PlayerState -> if (state is PlayerState.Completed) player.release() }
        }
        prepared(player)
        video.completePlayback()
        runCurrent()
        val loadsBefore: Int = video.loadedSources.size
        video.failPlayback(IllegalStateException("late"))
        video.reportBuffering(true)
        runCurrent()
        assertEquals(PlayerState.Idle, player.stateFlow.value, "a late report revived the released player")
        assertFalse(player.isBufferingFlow.value, "a late stall reached the released player")
        player.prepare(AudioSource.Remote("https://example.test/b.mp3"))
        runCurrent()
        val error: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Error>(error)
        assertIs<AudioPlayerReleasedException>(error.cause)
        assertEquals(loadsBefore, video.loadedSources.size, "a released player reached the video engine")
        assertEquals(1, video.disposeCount)
        collector.cancel()
    }
}
