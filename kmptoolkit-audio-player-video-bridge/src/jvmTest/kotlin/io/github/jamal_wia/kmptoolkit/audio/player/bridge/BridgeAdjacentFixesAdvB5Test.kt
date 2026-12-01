package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adjacent tests of the round 5 fixes (same defect classes as R5-S1 to R5-S3).
 *
 * Sentences checked: PlaybackEngine.setListener "replacing any previous one. Passing `null` detaches" (a replaced
 * forwarder is silent as soon as the call has ended, normally or not); PlaybackEngine.load "A `CancellationException`
 * thrown while the calling coroutine is still active ... counts as a load failure" (through the mapper, as every
 * failure); PlaybackEngine "durationMs, positionMs ... never a negative ... value".
 */
class BridgeAdjacentFixesAdvB5Test {

    private class Video(var duration: Long = 0L, var position: Long = 0L) : VideoPlaybackEngine {
        val installed: CopyOnWriteArrayList<VideoPlaybackEngineListener> = CopyOnWriteArrayList()
        var refuseInstall: Boolean = false
        var loadFailure: Throwable? = null

        override fun setListener(listener: VideoPlaybackEngineListener?) {
            if (refuseInstall) throw IllegalStateException("setListener refused")
            if (listener != null) installed += listener
        }

        override suspend fun load(source: VideoSource) {
            loadFailure?.let { throw it }
        }

        override fun start() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setLooping(looping: Boolean) = Unit
        override fun durationMs(): Long = duration
        override fun positionMs(): Long = position
        override fun bufferedPositionMs(): Long = 0L
        override fun release() = Unit
        override fun dispose() = Unit
    }

    @Test
    fun `a replaced forwarder is silent at once when the replacing install threw`() {
        val video = Video()
        val engine: PlaybackEngine = bridgeOver(video)
        val first = RecordingListener()
        engine.setListener(first)
        val oldForwarder: VideoPlaybackEngineListener = video.installed.single()
        oldForwarder.onCompleted()
        assertEquals(listOf("completed"), first.events.toList(), "control: the live forwarder reaches its listener")

        video.refuseInstall = true
        assertFailsWith<IllegalStateException> { engine.setListener(RecordingListener()) }
        oldForwarder.onBufferingChanged(true)

        assertEquals(listOf("completed"), first.events.toList(), "the replaced listener heard ${first.events.toList()}")
    }

    @Test
    fun `a detached forwarder is silent at once when the detach threw`() {
        val video = Video()
        val engine: PlaybackEngine = bridgeOver(video)
        val only = RecordingListener()
        engine.setListener(only)
        val forwarder: VideoPlaybackEngineListener = video.installed.single()

        video.refuseInstall = true
        assertFailsWith<IllegalStateException> { engine.setListener(null) }
        forwarder.onCompleted()

        assertTrue(only.events.isEmpty(), "a detached listener heard ${only.events.toList()}")
    }

    @Test
    fun `readings above zero and the zero itself pass through, extremes included`() {
        val video = Video(duration = Long.MAX_VALUE, position = 0L)
        val engine: PlaybackEngine = bridgeOver(video)
        assertEquals(Long.MAX_VALUE, engine.durationMs())
        assertEquals(0L, engine.positionMs())
        video.duration = 0L
        video.position = Long.MAX_VALUE
        assertEquals(0L, engine.durationMs())
        assertEquals(Long.MAX_VALUE, engine.positionMs())
    }

    @Test
    fun `an own cancellation of the video engine reaches the mapper and the player shows an error`() {
        val own = CancellationException("engine timeout")
        val video = Video().also { it.loadFailure = own }
        val player: AudioPlayer = createAudioPlayer(
            engine = bridgeOver(video),
            config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
        )
        try {
            runBlocking { withTimeout(10_000L) { player.prepare(AudioSource.Remote("https://example.test/a.mp3")) } }
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state, "state after prepare: $state")
            val mapped: Mapped = assertIs<Mapped>(state.cause, "the error was not mapped: ${state.cause}")
            assertSame(own, mapped.original)
        } finally {
            player.release()
        }
    }
}
