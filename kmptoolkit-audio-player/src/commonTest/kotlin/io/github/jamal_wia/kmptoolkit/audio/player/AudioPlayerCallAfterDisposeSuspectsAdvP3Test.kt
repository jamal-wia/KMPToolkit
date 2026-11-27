package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 3 (found by the real-thread re-entrancy storm, reduced to one thread): an engine that calls
 * `AudioPlayer.release()` from inside one of its own calls (the same hostile-engine shape as round 2's
 * `AudioPlayerEngineReentryGuardsAdvP2Test`, at calls that test did not arm: `durationMs`, `start`).
 *
 * Contract: `PlaybackEngine.dispose` "Called exactly once, from `AudioPlayer.release()`, after the last [release] ...;
 * nothing is called afterwards." and the `EngineAudioPlayer` KDoc "after each engine call [interrupted] tells whether such a
 * call changed the player; the transition then stops, leaving behind only what the new state owes".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerCallAfterDisposeSuspectsAdvP3Test {

    private val track: AudioSource = AudioSource.Remote("https://example.test/a.mp3")

    private class LoggingEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var disposed: Boolean = false
        val afterDispose: MutableList<String> = mutableListOf()
        val armed: MutableMap<String, () -> Unit> = mutableMapOf()

        private fun note(name: String) {
            if (disposed) afterDispose += name
        }

        private fun after(name: String) {
            armed.remove(name)?.invoke()
        }

        override fun start() { note("start"); inner.start(); after("start") }
        override fun pause() { note("pause"); inner.pause(); after("pause") }
        override fun seekTo(positionMs: Long) { note("seekTo"); inner.seekTo(positionMs); after("seekTo") }
        override fun setSpeed(speed: Float) { note("setSpeed"); inner.setSpeed(speed) }
        override fun setVolume(volume: Float) { note("setVolume"); inner.setVolume(volume) }
        override fun setLooping(looping: Boolean) { note("setLooping"); inner.setLooping(looping) }
        override fun durationMs(): Long { note("durationMs"); return inner.durationMs().also { after("durationMs") } }
        override fun positionMs(): Long { note("positionMs"); return inner.positionMs().also { after("positionMs") } }
        override fun release() { note("release-after-dispose"); inner.release() }
        override fun dispose() { inner.dispose(); disposed = true }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE, positionUpdateIntervalMs = 100L), StandardTestDispatcher(testScheduler))

    @Test
    fun `a release made by the engine inside the length read of play is not followed by a position read`() = runTest {
        val engine = LoggingEngine(RecordingPlaybackEngine(duration = 10_000L))
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(track)
        engine.armed["durationMs"] = { player.release() }
        player.play()
        runCurrent()
        assertEquals(1, engine.inner.disposeCount, "control: the engine's re-entrant release ran and disposed")
        assertEquals(emptyList(), engine.afterDispose, "the player called the disposed engine")
    }

    @Test
    fun `a release made by the engine inside the length read of a poll tick is not followed by a position read`() = runTest {
        val engine = LoggingEngine(RecordingPlaybackEngine(duration = 10_000L))
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(track)
            player.play()
            engine.armed["durationMs"] = { player.release() }
            advanceTimeBy(150L)
            runCurrent()
            assertEquals(1, engine.inner.disposeCount, "control: the engine's re-entrant release ran and disposed")
            assertEquals(emptyList(), engine.afterDispose, "the player called the disposed engine")
        } finally {
            player.release()
        }
    }

    @Test
    fun `a release made by the engine inside the start that answers a stale completion is not followed by a rate push`() = runTest {
        val engine = LoggingEngine(RecordingPlaybackEngine(duration = 10_000L))
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(track)
        player.play()
        // The completion is reported from inside the seek, so it is stamped before the seek moves the transport epoch
        // and handled right after it: stale (a completion the seek superseded), so a Playing player starts the engine again.
        engine.armed["seekTo"] = { engine.inner.listener?.onCompleted() }
        engine.armed["start"] = { player.release() }
        player.seekTo(2_000L)
        runCurrent()
        assertEquals(1, engine.inner.disposeCount, "control: the engine's re-entrant release ran and disposed")
        assertEquals(emptyList(), engine.afterDispose, "the player called the disposed engine")
    }
}
