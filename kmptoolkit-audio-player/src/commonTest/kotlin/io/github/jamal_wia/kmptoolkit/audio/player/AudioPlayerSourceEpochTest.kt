package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

/**
 * G2 (PLAN 5.3): a report of a source the player has told the engine to drop can never become the next source's outcome,
 * including a report the engine makes from inside the `release()` that dropped it. Engines report from their own
 * threads; here the report is made inside `release()`, so it is stamped while the dropping transition still holds the
 * lock and handled after it.
 */
class AudioPlayerSourceEpochTest {

    /** Fires [fire] from inside the next release(), before the engine drops its source. */
    private class ReleaseEchoEngine(private val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var fire: ((PlaybackEngineListener) -> Unit)? = null

        override fun release() {
            val action: ((PlaybackEngineListener) -> Unit)? = fire
            fire = null
            if (action != null) inner.listener?.let(action)
            inner.release()
        }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = kotlin.time.Duration.INFINITE), StandardTestDispatcher(testScheduler))

    private suspend fun TestScope.reportInsideDeferredRelease(fire: (PlaybackEngineListener) -> Unit): Pair<AudioPlayer, ReleaseEchoEngine> {
        val inner = RecordingPlaybackEngine().apply {
            loadDelayMs = 1_000L
            unwindDelayMs = 500L
        }
        val engine = ReleaseEchoEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        val first: Job = launch { player.prepare(AudioSource.Asset("a.mp3")) }
        runCurrent()
        assertEquals(PlayerState.Preparing, player.stateFlow.value)
        engine.fire = fire
        player.unload()
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        runCurrent() // the cancelled load is now unwinding (virtual time)
        inner.loadDelayMs = 0L
        inner.unwindDelayMs = 0L
        // Unconfined: resumes inline, inside the deferred release, when the unwinding load finishes.
        val second: Job = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            player.prepare(AudioSource.Asset("b.mp3"))
        }
        advanceTimeBy(700L)
        runCurrent()
        withTimeout(5_000L) {
            first.join()
            second.join()
        }
        return player to engine
    }

    @Test
    fun `a failure reported inside the deferred release of an unloaded load does not fail the prepare that follows`() = runTest {
        val (player: AudioPlayer, _) = reportInsideDeferredRelease { it.onFailed(IllegalStateException("A died")) }
        try {
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "B was reported as ${player.stateFlow.value}")
        } finally {
            player.release()
        }
    }

    @Test
    fun `a completion reported inside the deferred release of an unloaded load does not complete the prepare that follows`() = runTest {
        val (player: AudioPlayer, _) = reportInsideDeferredRelease { it.onCompleted() }
        try {
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "B was reported as ${player.stateFlow.value}")
        } finally {
            player.release()
        }
    }

    @Test
    fun `a stall reported inside the deferred release of an unloaded load never reaches the next source`() = runTest {
        val (player: AudioPlayer, _) = reportInsideDeferredRelease { it.onBufferingChanged(true) }
        try {
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
            assertFalse(player.isBufferingFlow.value, "the stall of the dropped source reached the next one")
        } finally {
            player.release()
        }
    }

    @Test
    fun `reports made inside the release of an unload are dropped and the next source starts clean`() = runTest {
        val inner = RecordingPlaybackEngine()
        val engine = ReleaseEchoEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(AudioSource.Asset("a.mp3"))
        player.play()
        engine.fire = {
            it.onBufferingChanged(true)
            it.onFailed(IllegalStateException("A died"))
            it.onCompleted()
        }

        player.unload()
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        player.prepare(AudioSource.Asset("b.mp3"))

        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        assertFalse(player.isBufferingFlow.value)
        player.release()
    }

    @Test
    fun `a report made inside the release of a replaced source is dropped when the next prepare supersedes it`() = runTest {
        val inner = RecordingPlaybackEngine()
        val engine = ReleaseEchoEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(AudioSource.Asset("a.mp3"))
        engine.fire = { it.onFailed(IllegalStateException("A died while being replaced")) }

        player.unload()
        player.prepare(AudioSource.Asset("b.mp3"))
        player.play()

        assertEquals(PlayerState.Playing(10_000L, 0L), player.stateFlow.value)
        player.release()
    }
}
