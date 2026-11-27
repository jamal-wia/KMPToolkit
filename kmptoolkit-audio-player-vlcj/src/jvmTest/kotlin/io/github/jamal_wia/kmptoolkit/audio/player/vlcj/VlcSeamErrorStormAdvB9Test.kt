package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcPlaybackException
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcUnavailableException
import java.io.FileNotFoundException
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * The VLCJ wrapper through its seam over seeded lifecycles in which loads and playback fail with video types, some of
 * them as the engine's own cancellation. The guide: "No video type is anywhere in the cause chain"; a failed load or a
 * failure after it is a `PlayerState.Error`; release leaves the player `Idle` and disposes once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VlcSeamErrorStormAdvB9Test {

    private class Video(val fake: FakeVideoPlaybackEngine = FakeVideoPlaybackEngine(1_000L)) :
        VideoPlaybackEngine by fake {
        var installed: VideoPlaybackEngineListener? = null
        var loadFailure: Throwable? = null
        var disposals: Int = 0

        override fun setListener(listener: VideoPlaybackEngineListener?) {
            installed = listener
        }

        override suspend fun load(source: VideoSource) {
            loadFailure?.let { throw it }
            fake.load(source)
        }

        override fun dispose() {
            disposals++
        }
    }

    private fun failure(kind: Int): Throwable = when (kind) {
        0 -> VlcPlaybackException("playback")
        1 -> VlcUnavailableException("unavailable", VlcPlaybackException("below"))
        2 -> VideoPlayerReleasedException()
        3 -> IllegalStateException("plain over video", VlcPlaybackException("below"))
        4 -> FileNotFoundException("gone")
        else -> CancellationException("own").apply { initCause(VideoPlayerReleasedException()) }
    }

    @Test
    fun `no lifecycle lets a video type into an error cause chain`() = runTest {
        var errors = 0
        for (seed in 1..300) {
            val video = Video()
            val player: AudioPlayer = createAudioPlayer(
                engine = vlcjAudioEngine(emptyList(), null, emptyList()) { _: List<String>, _: ClassLoader -> video },
                config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
                coroutineContext = StandardTestDispatcher(testScheduler),
            )
            val random = Random(seed.toLong())
            for (step in 0 until 14) {
                val op: Int = random.nextInt(6)
                val context = "seed $seed, step $step, op $op"
                var failed = false
                when (op) {
                    0 -> {
                        video.loadFailure = null
                        launch { player.prepare(AudioSource.File("/clip")) }
                    }
                    1 -> {
                        video.loadFailure = failure(random.nextInt(6))
                        failed = true
                        launch { player.prepare(AudioSource.File("/clip")) }
                    }
                    2 -> player.play()
                    3 -> player.pause()
                    4 -> if (player.stateFlow.value is PlayerState.Playing) {
                        failed = true
                        video.installed?.onFailed(failure(random.nextInt(6)))
                    }
                    else -> player.unload()
                }
                runCurrent()
                val state: PlayerState = player.stateFlow.value
                if (failed) assertIs<PlayerState.Error>(state, context)
                if (state is PlayerState.Error) {
                    errors++
                    var current: Throwable? = state.cause
                    var links = 0
                    while (current != null && links++ < 32) {
                        assertFalse(
                            current.javaClass.name.startsWith("io.github.jamal_wia.kmptoolkit.video"),
                            "$context: ${current.javaClass.name}",
                        )
                        current = current.cause
                    }
                }
            }
            player.release()
            runCurrent()
            assertEquals(PlayerState.Idle, player.stateFlow.value, "seed $seed")
            assertEquals(1, video.disposals, "seed $seed")
        }
        assertTrue(errors > 0, "control: errors happened")
    }
}
