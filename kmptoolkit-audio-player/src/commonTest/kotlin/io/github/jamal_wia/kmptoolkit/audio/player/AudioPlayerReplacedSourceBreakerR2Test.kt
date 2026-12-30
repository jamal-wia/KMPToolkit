package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Breaker round 2 of group grp-b (ticket 7.0.0): attacks the round-1 fix of B-1 (a `prepare` over a loaded source
 * frees it first, `engineHoldsSource`, `EngineAudioPlayer.prepare` started block).
 *
 * Contract: PLAN 8.1 "A late report of a dropped source can no longer complete or fail the next one (G2)"; the engine
 * contract "Never call the listener after release() returns ... A call already running on another thread has returned
 * before release() returns"; "prepare never throws on failure" (`AudioPlayer.prepare`); `isBufferingFlow` "reset to
 * false on ... Error ... and every new prepare"; the player "never runs two loads at once".
 */
class AudioPlayerReplacedSourceBreakerR2Test {

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer = createAudioPlayer(
        engine,
        AudioPlayerConfig(loadTimeout = Duration.INFINITE),
        StandardTestDispatcher(testScheduler),
    )

    /** Runs [onRelease] inside release() before the source is dropped, and logs release/load order. */
    private class HookedEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var onRelease: ((PlaybackEngineListener) -> Unit)? = null
        val log: MutableList<String> = mutableListOf()

        override suspend fun load(source: AudioSource) {
            log += "load:$source"
            inner.load(source)
        }

        override fun release() {
            log += "release"
            val hook: ((PlaybackEngineListener) -> Unit)? = onRelease
            onRelease = null
            inner.listener?.let { listener: PlaybackEngineListener -> hook?.invoke(listener) }
            inner.release()
        }
    }

    @Test
    fun `reports the replaced source makes from inside the release a prepare makes are dropped`() = runTest {
        val inner = RecordingPlaybackEngine()
        val engine = HookedEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(AudioSource.Asset("a.mp3"))
            player.play()
            engine.onRelease = { listener: PlaybackEngineListener ->
                listener.onBufferingChanged(true)
                listener.onFailed(IllegalStateException("A died while being dropped"))
                listener.onCompleted()
            }
            player.prepare(AudioSource.Asset("b.mp3"))
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
            assertFalse(player.isBufferingFlow.value, "a stall of A reached B")
            val bLoad: Int = engine.log.indexOf("load:Asset(path=b.mp3)")
            assertTrue(bLoad > 0 && engine.log[bLoad - 1] == "release", "A is dropped before B loads: ${engine.log}")
            assertEquals(1, inner.maxConcurrentLoads)
            assertEquals(0, inner.releasesDuringLoad)
        } finally {
            player.release()
        }
    }

    @Test
    fun `a prepare whose release of the stalled previous source throws settles on Error and the next prepare is clean`() = runTest {
        val inner = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(inner)
        try {
            player.prepare(AudioSource.Asset("a.mp3"))
            player.play()
            inner.position = 4_000L
            inner.setBuffering(true)
            assertTrue(player.isBufferingFlow.value, "control: A is stalled")
            val failure = IllegalStateException("cannot drop A")
            inner.releaseFailure = failure
            player.prepare(AudioSource.Asset("b.mp3")) // must not throw
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state)
            assertSame(failure, state.cause)
            assertFalse(player.isBufferingFlow.value, "Error resets buffering")
            assertEquals(0L, player.playbackPositionFlow.value)
            assertEquals(listOf<AudioSource>(AudioSource.Asset("a.mp3")), inner.loadedSources, "B never reached the engine")

            // Polling must be stopped: an Error never moves.
            inner.position = 6_000L
            advanceTimeBy(1_000L)
            assertSame(state, player.stateFlow.value)

            inner.releaseFailure = null
            player.prepare(AudioSource.Asset("c.mp3"))
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
            assertFalse(player.isBufferingFlow.value)
            assertEquals(0, inner.releasesDuringLoad)
        } finally {
            player.release()
        }
        assertEquals(1, inner.disposeCount)
    }

    @Test
    fun `a prepare superseding one still loading never frees under a running load`() = runTest {
        val inner = RecordingPlaybackEngine()
        val engine = HookedEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(AudioSource.Asset("a.mp3"))
            inner.loadDelayMs = 1_000L
            inner.unwindDelayMs = 300L
            val b: Job = launch { player.prepare(AudioSource.Asset("b.mp3")) }
            runCurrent()
            assertEquals(PlayerState.Preparing, player.stateFlow.value)
            inner.loadDelayMs = 0L
            inner.unwindDelayMs = 0L
            val c: Job = launch { player.prepare(AudioSource.Asset("c.mp3")) }
            advanceTimeBy(400L)
            runCurrent()
            b.join()
            c.join()
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
            assertEquals(0, inner.releasesDuringLoad, "log: ${engine.log}")
            assertEquals(1, inner.maxConcurrentLoads)
            assertEquals("load:Asset(path=c.mp3)", engine.log.last())
        } finally {
            player.release()
        }
    }

    @Test
    fun `a blank file over a loaded source fails without wedging the next prepare`() = runTest {
        val inner = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(inner)
        try {
            player.prepare(AudioSource.Asset("a.mp3"))
            player.play()
            player.prepare(AudioSource.File("   "))
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state)
            assertIs<IllegalArgumentException>(state.cause)
            player.prepare(AudioSource.Asset("b.mp3"))
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
            assertEquals(0, inner.releasesDuringLoad)
        } finally {
            player.release()
        }
    }
}
