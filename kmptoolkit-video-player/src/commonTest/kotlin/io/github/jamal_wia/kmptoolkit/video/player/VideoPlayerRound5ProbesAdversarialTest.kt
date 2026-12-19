package io.github.jamal_wia.kmptoolkit.video.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Round 5 probe that the shared state machine answers as documented: unload racing a load and the next
 * prepare.
 */
class VideoPlayerRound5ProbesAdversarialTest {

    /** An engine whose every load waits for [open], so a test decides when loads end. */
    private class GatedEngine : VideoPlaybackEngine {
        val open: CompletableDeferred<Unit> = CompletableDeferred()
        var attached: VideoPlaybackEngineListener? = null
        var active: Int = 0
        var maxActive: Int = 0
        var loads: Int = 0
        var releases: Int = 0
        var disposes: Int = 0
        override fun setListener(listener: VideoPlaybackEngineListener?) { attached = listener }
        override suspend fun load(source: VideoSource) {
            loads++
            active++
            maxActive = maxOf(maxActive, active)
            try {
                open.await()
            } finally {
                active--
            }
        }
        override fun start() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setLooping(looping: Boolean) = Unit
        override fun durationMs(): Long = 10_000L
        override fun positionMs(): Long = 0L
        override fun bufferedPositionMs(): Long = 0L
        override fun release() { releases++ }
        override fun dispose() { disposes++ }
    }

    @Test
    fun `unload during a load followed at once by a prepare never loads under the unwinding load`() = runTest {
        val engine = GatedEngine()
        val player: VideoPlayer = createVideoPlayer(engine, VideoPlayerConfig(), StandardTestDispatcher(testScheduler))
        try {
            val first = launch { player.prepare(VideoSource.Asset("a.mp4")) }
            runCurrent()
            player.unload()
            val second = launch { player.prepare(VideoSource.Asset("b.mp4")) }
            runCurrent()
            engine.open.complete(Unit)
            runCurrent()
            first.join()
            second.join()
            assertEquals(1, engine.maxActive, "the second load started while the first still unwound")
            assertIs<VideoPlayerState.Ready>(player.stateFlow.value)
        } finally {
            player.release()
        }
    }
}
