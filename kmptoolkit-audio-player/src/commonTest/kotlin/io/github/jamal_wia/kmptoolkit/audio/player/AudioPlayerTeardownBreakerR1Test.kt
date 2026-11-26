package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

/**
 * Breaker round 1 of group grp-b (ticket 7.0.0): G3 dispose ordering under chained deferrals and re-entrancy, and the
 * D5 load timeout against engines that do not unwind the way the contract hopes.
 *
 * Contract: `PlaybackEngine.dispose` "Called exactly once, from AudioPlayer.release(), after the last release (which may
 * itself be deferred until an abandoned load unwinds); nothing is called afterwards" (PLAN 3.2, 5.3 G3);
 * `AudioPlayer.prepare` "A source that has not settled by then is abandoned: the engine's load is cancelled, nothing
 * stays loaded, and the state becomes Error holding an AudioPlayerLoadTimeoutException" (PLAN 2.6, 5.3 D5).
 */
class AudioPlayerTeardownBreakerR1Test {

    private fun TestScope.newPlayer(engine: PlaybackEngine, timeout: Duration = Duration.INFINITE): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = timeout), StandardTestDispatcher(testScheduler))

    /** Records every engine call after dispose(), to prove "nothing is called afterwards". */
    private class AfterDisposeEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        val callsAfterDispose: MutableList<String> = mutableListOf()
        var onRelease: (() -> Unit)? = null
        var onDispose: (() -> Unit)? = null

        private fun note(call: String) {
            if (inner.disposeCount > 0) callsAfterDispose += call
        }

        override fun release() {
            note("release")
            inner.release()
            onRelease?.invoke()
        }

        override fun dispose() {
            note("dispose")
            inner.dispose()
            onDispose?.invoke()
        }

        override fun setListener(listener: PlaybackEngineListener?) {
            note("setListener")
            inner.setListener(listener)
        }

        override fun start() {
            note("start")
            inner.start()
        }

        override fun seekTo(positionMs: Long) {
            note("seekTo")
            inner.seekTo(positionMs)
        }
    }

    @Test
    fun `release while an unload is still waiting for the abandoned load disposes once after both releases`() = runTest {
        val inner = RecordingPlaybackEngine().apply {
            loadDelayMs = 1_000L
            unwindDelayMs = 500L
        }
        val engine = AfterDisposeEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        val loading: Job = launch { player.prepare(AudioSource.Asset("a.mp3")) }
        runCurrent()
        assertEquals(PlayerState.Preparing, player.stateFlow.value)

        player.unload() // deferred free #1 (no dispose), waiting for the load to unwind
        runCurrent()
        player.release() // deferred free #2 (with dispose), waiting for free #1's placeholder
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(0, inner.releaseCount, "nothing is freed under a load that is still unwinding")
        assertEquals(0, inner.disposeCount)

        advanceTimeBy(600L)
        runCurrent()
        loading.join()

        assertEquals(listOf("release", "release", "dispose"), inner.freeLog, "dispose runs after the last release")
        assertEquals(1, inner.disposeCount)
        assertEquals(0, inner.releasesDuringLoad)
        assertEquals(emptyList<String>(), engine.callsAfterDispose)
        assertEquals(PlayerState.Idle, player.stateFlow.value)

        player.prepare(AudioSource.Asset("b.mp3"))
        val refused: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Error>(refused)
        assertIs<AudioPlayerReleasedException>(refused.cause)
        assertEquals(emptyList<String>(), engine.callsAfterDispose, "a prepare after release does not touch a disposed engine")
    }

    @Test
    fun `release called back from inside the deferred release of an unload disposes once and last`() = runTest {
        val inner = RecordingPlaybackEngine().apply {
            loadDelayMs = 1_000L
            unwindDelayMs = 500L
        }
        val engine = AfterDisposeEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        val loading: Job = launch { player.prepare(AudioSource.Asset("a.mp3")) }
        runCurrent()
        player.unload()
        // The platform tears the whole player down from inside its own release (an app reacting to a callback).
        engine.onRelease = {
            engine.onRelease = null
            player.release()
        }
        advanceTimeBy(600L)
        runCurrent()
        loading.join()

        assertEquals(1, inner.disposeCount, "dispose exactly once")
        assertEquals("dispose", inner.freeLog.last(), "dispose is the last free: ${inner.freeLog}")
        assertEquals(emptyList<String>(), engine.callsAfterDispose)
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertFalse(player.isBufferingFlow.value)
    }

    @Test
    fun `reports made from inside dispose are dropped`() = runTest {
        val inner = RecordingPlaybackEngine()
        val engine = AfterDisposeEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(AudioSource.Asset("a.mp3"))
        player.play()
        val captured: PlaybackEngineListener = requireNotNull(inner.listener)
        engine.onDispose = {
            captured.onBufferingChanged(true)
            captured.onFailed(IllegalStateException("late"))
            captured.onCompleted()
        }
        player.release()
        assertEquals(1, inner.disposeCount, "control: dispose ran")
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(0L, player.playbackPositionFlow.value)
        assertFalse(player.isBufferingFlow.value)
        assertEquals(emptyList<String>(), engine.callsAfterDispose)
    }

    /** Swallows the timer's cancellation and finishes the load anyway after a slow unwind: a G4-violating engine. */
    private class SwallowingEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var loadReturned: Boolean = false
            private set
        var releasesAfterLoadReturned: Int = 0
            private set

        override suspend fun load(source: AudioSource) {
            try {
                delay(Long.MAX_VALUE)
            } catch (_: CancellationException) {
                withContext(NonCancellable) { delay(2_000L) }
            }
            inner.position = 0L
            loadReturned = true
        }

        override fun release() {
            if (loadReturned) releasesAfterLoadReturned++
            inner.release()
        }
    }

    @Test
    fun `a load that swallows the timeout and completes anyway still ends in the timeout with nothing loaded`() = runTest {
        val inner = RecordingPlaybackEngine()
        val engine = SwallowingEngine(inner)
        val player: AudioPlayer = newPlayer(engine, timeout = 30.seconds)
        try {
            val loading: Job = launch { player.prepare(AudioSource.Remote("https://example.test/slow.mp3")) }
            advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(PlayerState.Preparing, player.stateFlow.value, "the engine is still unwinding its cancelled load")
            advanceTimeBy(2_001L)
            runCurrent()
            loading.join()
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state)
            assertIs<AudioPlayerLoadTimeoutException>(state.cause)
            assertTrue(engine.loadReturned, "control: the engine did load the source")
            assertEquals(1, engine.releasesAfterLoadReturned, "what the engine loaded after the deadline is freed")
            player.play()
            assertEquals(0, inner.started, "nothing playable is left behind")
        } finally {
            player.release()
        }
    }

    @Test
    fun `a load that turns the timer's cancellation into an error of its own still reports the timeout`() = runTest {
        val inner = RecordingPlaybackEngine().apply {
            loadDelayMs = Long.MAX_VALUE
            failureWhenCancelled = IllegalStateException("socket closed")
        }
        val player: AudioPlayer = newPlayer(inner, timeout = 5.seconds)
        try {
            val loading: Job = launch { player.prepare(AudioSource.Remote("https://example.test/slow.mp3")) }
            advanceTimeBy(5_001L)
            runCurrent()
            loading.join()
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state)
            val timeout: AudioPlayerLoadTimeoutException = assertIs<AudioPlayerLoadTimeoutException>(state.cause)
            assertEquals(5.seconds, timeout.timeout)
            assertFalse(player.isBufferingFlow.value)
        } finally {
            player.release()
        }
    }
}
