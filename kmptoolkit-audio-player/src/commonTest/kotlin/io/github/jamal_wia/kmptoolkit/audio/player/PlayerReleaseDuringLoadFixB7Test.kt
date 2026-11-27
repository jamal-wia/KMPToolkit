package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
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
 * Round 7 fix of R7-S2: `release()` during a load detaches the listener only after the abandoned load has unwound.
 *
 * Sentences: PlaybackEngine "Any method may be called from any thread ... never two at once" (the detach never overlaps
 * the engine's `load`); `PlaybackEngine.setListener` "the player does this when it is released, after any load it
 * abandoned has returned and before it frees the source"; "If a method throws anyway ... `release()` leaves the player
 * Idle and disposed" (a throwing detach on the deferred path is dropped, the teardown still completes). The synchronous
 * path, where a throwing detach is rethrown, is pinned by AudioPlayerCatalogueAdvP1Test ("a listener detach that throws
 * still frees and disposes the engine").
 */
class PlayerReleaseDuringLoadFixB7Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private class DetachWatchingEngine(
        private val inner: RecordingPlaybackEngine,
        private val detachFailure: Throwable?,
    ) : PlaybackEngine by inner {
        val log: MutableList<String> = mutableListOf()
        var loadsRunningAtDetach: Int = -1
        var detachCalls: Int = 0

        override fun setListener(listener: PlaybackEngineListener?) {
            inner.setListener(listener)
            if (listener != null) return
            detachCalls++
            loadsRunningAtDetach = inner.activeLoads
            log += "detach"
            detachFailure?.let { failure: Throwable -> throw failure }
        }

        override fun release() {
            log += "release"
            inner.release()
        }

        override fun dispose() {
            log += "dispose"
            inner.dispose()
        }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE), StandardTestDispatcher(testScheduler))

    private fun parkedEngine(): RecordingPlaybackEngine = RecordingPlaybackEngine().apply {
        loadDelayMs = Long.MAX_VALUE
        unwindDelayMs = 500L
    }

    @Test
    fun `release during a parked load detaches after the load returned and before release and dispose`() = runTest {
        val inner: RecordingPlaybackEngine = parkedEngine()
        val engine = DetachWatchingEngine(inner, detachFailure = null)
        val player: AudioPlayer = newPlayer(engine)
        val loading: Job = launch { player.prepare(source) }
        runCurrent()
        assertEquals(1, inner.activeLoads, "control: the load is parked in the engine")
        engine.log.clear()
        engine.detachCalls = 0

        player.release()
        runCurrent()
        assertEquals(0, engine.detachCalls, "the listener was detached while the load was still unwinding")
        assertEquals(emptyList(), engine.log, "the engine was called while the load was still unwinding")

        advanceTimeBy(500L)
        runCurrent()

        assertTrue(loading.isCompleted, "control: the load unwound")
        assertEquals(1, engine.detachCalls, "the listener is detached exactly once")
        assertEquals(0, engine.loadsRunningAtDetach, "the detach overlapped the load")
        assertEquals(listOf("detach", "release", "dispose"), engine.log)
    }

    @Test
    fun `a detach that throws on the deferred path still releases and disposes and the player ends released`() = runTest {
        val inner: RecordingPlaybackEngine = parkedEngine()
        val engine = DetachWatchingEngine(inner, detachFailure = IllegalStateException("detach refused"))
        val player: AudioPlayer = newPlayer(engine)
        val loading: Job = launch { player.prepare(source) }
        runCurrent()
        assertEquals(1, inner.activeLoads, "control: the load is parked in the engine")
        engine.log.clear()

        player.release()
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        advanceTimeBy(500L)
        runCurrent()

        assertTrue(loading.isCompleted, "control: the load unwound")
        assertEquals(1, engine.detachCalls, "control: the throwing detach really ran")
        assertEquals(listOf("detach", "release", "dispose"), engine.log)
        assertEquals(1, inner.disposeCount)
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        player.prepare(source)
        val refused: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Error>(refused)
        assertIs<AudioPlayerReleasedException>(refused.cause)
    }
}
