package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.RepeatMode
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import java.io.FileNotFoundException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** The real player state machine over the bridge over the video fake: the seam the desktop adapters use. */
@OptIn(ExperimentalCoroutinesApi::class)
class VideoBackedPlayerIntegrationTest {

    private fun TestScope.playerOver(video: FakeVideoPlaybackEngine, mapped: Boolean = true): AudioPlayer =
        createAudioPlayer(
            engine = bridgeOver(video, mapFailure = { cause: Throwable -> if (mapped) Mapped(cause) else cause }),
            // An asset is resolved on Dispatchers.IO, a real thread: the test scheduler would skip the 30 s default
            // deadline while it waits for that thread.
            config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
            coroutineContext = StandardTestDispatcher(testScheduler),
        )

    @Test
    fun `prepare play and complete go through the video engine`() = runTest {
        val video = FakeVideoPlaybackEngine(durationMs = 2_000L)
        val player: AudioPlayer = playerOver(video)

        player.prepare(AudioSource.Remote("https://example.test/a.mp3"))
        runCurrent()
        assertEquals(PlayerState.Ready(2_000L), player.stateFlow.value)

        player.play()
        runCurrent()
        assertIs<PlayerState.Playing>(player.stateFlow.value)
        video.completePlayback()
        runCurrent()

        assertEquals(PlayerState.Completed(2_000L), player.stateFlow.value)
        player.release()
        runCurrent()
        assertEquals(1, video.disposeCount)
    }

    @Test
    fun `prepare over a loaded source releases the engine once before the new load`() = runTest {
        val video = FakeVideoPlaybackEngine()
        val player: AudioPlayer = playerOver(video)
        player.prepare(AudioSource.File("/a.mp3"))
        runCurrent()
        assertEquals(0, video.releaseCount, "a first prepare releases nothing")

        player.prepare(AudioSource.File("/b.mp3"))
        runCurrent()

        assertEquals(1, video.releaseCount)
        assertEquals(2, video.loadedSources.size)
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
    }

    @Test
    fun `a failed load is reported once as the mapped error`() = runTest {
        val video = FakeVideoPlaybackEngine()
        video.loadFailure = FileNotFoundException("gone")
        val player: AudioPlayer = playerOver(video)

        player.prepare(AudioSource.Asset("missing.mp3"))
        runCurrent()

        val error = assertIs<PlayerState.Error>(player.stateFlow.value)
        assertIs<Mapped>(error.cause)
        assertTrue((error.cause as Mapped).original is FileNotFoundException)
    }

    @Test
    fun `a playback failure after load becomes the mapped error`() = runTest {
        val video = FakeVideoPlaybackEngine()
        val player: AudioPlayer = playerOver(video)
        player.prepare(AudioSource.File("/a.mp3"))
        runCurrent()
        player.play()
        runCurrent()

        video.failPlayback(IllegalStateException("decoder"))
        runCurrent()

        assertIs<Mapped>(assertIs<PlayerState.Error>(player.stateFlow.value).cause)
    }

    @Test
    fun `volume repeat and speed reach the video engine`() = runTest {
        val video = FakeVideoPlaybackEngine()
        val player: AudioPlayer = playerOver(video)
        player.setVolume(0.3f)
        player.setPlaybackSpeed(2f)
        player.setRepeatMode(RepeatMode.One)

        player.prepare(AudioSource.File("/a.mp3"))
        runCurrent()

        assertEquals(0.3f, video.appliedVolume)
        assertEquals(2f, video.appliedSpeed)
        assertTrue(video.isLooping)
    }
}
