package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcPlaybackException
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcUnavailableException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * The VLCJ wrapper through its seam. AudioPlayerConfig.loadTimeout bounds every load, whatever the engine throws while
 * it unwinds; VlcAudioPlayerException KDoc and the guide: no video type is anywhere in the cause chain.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VlcSeamTimeoutAdvB9Test {

    private class Video(val fake: FakeVideoPlaybackEngine = FakeVideoPlaybackEngine(1_000L)) :
        VideoPlaybackEngine by fake {
        var onCancel: Throwable? = null
        var parks: Boolean = false

        override suspend fun load(source: VideoSource) {
            if (!parks) return fake.load(source)
            try {
                awaitCancellation()
            } finally {
                onCancel?.let { throw it }
            }
        }
    }

    private fun assertNoVideoType(start: Throwable) {
        var current: Throwable? = start
        var links = 0
        while (current != null && links++ < 32) {
            assertFalse(
                current.javaClass.name.startsWith("io.github.jamal_wia.kmptoolkit.video"),
                "a video type in the chain: ${current.javaClass.name}",
            )
            current = current.cause
        }
    }

    @Test
    fun `a load that throws a video type while the timeout unwinds it still ends as the load timeout`() = runTest {
        val thrown: List<Throwable?> = listOf(
            null,
            VlcPlaybackException("unwinding"),
            VlcUnavailableException("unwinding", VlcPlaybackException("below")),
            VideoPlayerReleasedException(),
        )
        for (unwinding: Throwable? in thrown) {
            val video = Video()
            val player: AudioPlayer = createAudioPlayer(
                engine = vlcjAudioEngine(emptyList(), null, emptyList()) { _: List<String>, _: ClassLoader -> video },
                config = AudioPlayerConfig(loadTimeout = 500.milliseconds),
                coroutineContext = StandardTestDispatcher(testScheduler),
            )
            video.parks = true
            video.onCancel = unwinding

            launch { player.prepare(AudioSource.File("/stuck")) }
            runCurrent()
            assertEquals(PlayerState.Preparing, player.stateFlow.value, "control: the load is parked, $unwinding")
            advanceTimeBy(501L)
            runCurrent()

            val error: PlayerState.Error = assertIs<PlayerState.Error>(player.stateFlow.value, "$unwinding")
            assertIs<AudioPlayerLoadTimeoutException>(error.cause, "$unwinding")
            assertNoVideoType(error.cause)

            video.parks = false
            launch { player.prepare(AudioSource.File("/next")) }
            runCurrent()
            assertIs<PlayerState.Ready>(player.stateFlow.value, "the player is reusable, $unwinding")
            player.release()
            runCurrent()
            assertEquals(PlayerState.Idle, player.stateFlow.value)
        }
    }
}
