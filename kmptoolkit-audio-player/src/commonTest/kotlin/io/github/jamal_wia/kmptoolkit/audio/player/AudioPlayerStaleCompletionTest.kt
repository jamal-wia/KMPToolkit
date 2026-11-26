package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * PLAN 2.8: a completion stamped before a transport call that moved the playhead off the end is dropped; if the player
 * is `Playing` it then asserts `engine.start()` and `engine.setSpeed(...)` again. The completion is made to arrive the
 * way a platform's event does: from another thread, queued while the transition runs, so it is stamped before the
 * transport call's epoch bump and handled after it.
 */
class AudioPlayerStaleCompletionTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    /** Fires [fire] from inside the next seekTo, pause or release, as an event queued by another thread. */
    private class EchoEngine(private val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var fire: ((PlaybackEngineListener) -> Unit)? = null

        private fun echo() {
            val action: ((PlaybackEngineListener) -> Unit)? = fire
            fire = null
            if (action != null) inner.listener?.let(action)
        }

        override fun seekTo(positionMs: Long) {
            inner.seekTo(positionMs)
            echo()
        }

        override fun pause() {
            inner.pause()
            echo()
        }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))

    @Test
    fun `a completion dropped while Playing asserts the start and the speed again`() = runTest {
        val inner = RecordingPlaybackEngine()
        val engine = EchoEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.setPlaybackSpeed(1.5f)
        player.play()
        val startedBefore: Int = inner.started
        inner.position = 9_990L
        engine.fire = { it.onCompleted() }

        player.seekTo(2_000L)

        assertEquals(PlayerState.Playing(10_000L, 2_000L), player.stateFlow.value)
        assertEquals(startedBefore + 1, inner.started, "the engine was not started again after the stale completion")
        assertEquals(1.5f, inner.appliedSpeed, "the speed was not applied again with the start")
        player.release()
    }

    @Test
    fun `a completion dropped while Paused starts nothing`() = runTest {
        val inner = RecordingPlaybackEngine()
        val engine = EchoEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        player.pause()
        val startedBefore: Int = inner.started
        engine.fire = { it.onCompleted() }

        player.seekTo(2_000L)

        assertIs<PlayerState.Paused>(player.stateFlow.value)
        assertEquals(startedBefore, inner.started, "a paused player was started by a stale completion")
        player.release()
    }

    @Test
    fun `a seek onto the end does not make the completion stale`() = runTest {
        val inner = RecordingPlaybackEngine()
        val engine = EchoEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        val startedBefore: Int = inner.started
        engine.fire = { it.onCompleted() }

        player.seekTo(10_000L)

        assertEquals(PlayerState.Completed(10_000L), player.stateFlow.value)
        assertEquals(startedBefore, inner.started)
        player.release()
    }

    @Test
    fun `a completion reported before a stop does not complete the player that stop made Ready`() = runTest {
        val inner = RecordingPlaybackEngine()
        val engine = EchoEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        engine.fire = { it.onCompleted() }

        player.stop()

        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "the stale completion ended a stopped player")
        player.release()
    }

    @Test
    fun `a completion reported during the rewind of a play from the end is stale and the player keeps playing`() = runTest {
        val inner = RecordingPlaybackEngine()
        val engine = EchoEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        inner.position = 10_000L
        requireNotNull(inner.listener).onCompleted()
        assertEquals(PlayerState.Completed(10_000L), player.stateFlow.value)
        val startedBefore: Int = inner.started
        engine.fire = { it.onCompleted() }

        player.play()

        assertEquals(PlayerState.Playing(10_000L, 0L), player.stateFlow.value)
        assertEquals(startedBefore + 2, inner.started, "play starts once and the stale completion asserts the start again")
        player.release()
    }

    @Test
    fun `a completion that arrives after the transition and was reported after the seek still completes`() = runTest {
        val inner = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(inner)
        player.prepare(source)
        player.play()
        player.seekTo(2_000L)
        inner.position = 10_000L

        requireNotNull(inner.listener).onCompleted()

        assertEquals(PlayerState.Completed(10_000L), player.stateFlow.value, "a genuine completion after the seek was dropped")
        player.release()
    }
}
