package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
 * G3 (PLAN 5.3): `PlaybackEngine.dispose()` runs exactly once per player, from `release()`, after the last `release()` of
 * the source (which can itself be deferred until an abandoned load unwinds), never from `unload()`, and nothing is
 * called on the engine afterwards. It runs, and the load placeholder completes, whatever the engine throws.
 */
class AudioPlayerDisposeOrderTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private fun TestScope.newPlayer(engine: RecordingPlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE), StandardTestDispatcher(testScheduler))

    @Test
    fun `release frees the source and then disposes the engine once`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)

        player.release()
        player.release()
        player.close()

        assertEquals(1, engine.disposeCount)
        assertEquals(listOf("release", "dispose"), engine.freeLog)
    }

    @Test
    fun `a player that was never loaded is still disposed once by release`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)

        player.release()

        assertEquals(1, engine.disposeCount)
        assertEquals(listOf("release", "dispose"), engine.freeLog)
    }

    @Test
    fun `unload never disposes the engine and the next prepare still works`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.unload()
        player.unload()
        player.prepare(source)
        player.unload()

        assertEquals(0, engine.disposeCount, "unload disposed a reusable engine")

        player.release()
        assertEquals(1, engine.disposeCount)
    }

    @Test
    fun `release during a load that unwinds later disposes after the deferred release exactly once`() = runTest {
        val engine = RecordingPlaybackEngine().apply {
            loadDelayMs = Long.MAX_VALUE
            unwindDelayMs = 500L
        }
        val player: AudioPlayer = newPlayer(engine)
        val loading: Job = launch { player.prepare(source) }
        runCurrent()
        assertEquals(PlayerState.Preparing, player.stateFlow.value)

        player.release()
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(0, engine.disposeCount, "disposed under a load that is still unwinding")
        assertEquals(emptyList(), engine.freeLog, "the engine was freed under a load that is still unwinding")

        player.release()
        advanceTimeBy(500L)
        runCurrent()

        assertTrue(loading.isCompleted)
        assertEquals(listOf("release", "dispose"), engine.freeLog, "dispose runs after the deferred release")
        assertEquals(1, engine.disposeCount, "dispose count after two releases")
    }

    @Test
    fun `nothing is called on the engine after dispose`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.release()
        val log: List<String> = engine.freeLog.toList()
        val before: List<Int> = engine.engineCalls()

        player.play()
        player.pause()
        player.stop()
        player.seekTo(1_000L)
        player.seekForward()
        player.seekBackward()
        player.replay()
        player.setPlaybackSpeed(2f)
        player.setVolume(0.5f)
        player.setMuted(true)
        player.setRepeatMode(RepeatMode.One)
        player.unload()
        player.prepare(source)
        player.release()

        assertEquals(before, engine.engineCalls(), "a call reached the engine after dispose")
        assertEquals(log, engine.freeLog)
    }

    private fun RecordingPlaybackEngine.engineCalls(): List<Int> = listOf(
        started, paused, seekTargets.size, volumePushes.size, loadedSources.size, releaseCount, disposeCount, positionReads,
    )

    @Test
    fun `a release that throws still disposes the engine once and the player ends Idle`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        val boom = IllegalStateException("release failed")
        engine.releaseFailure = boom

        val thrown: IllegalStateException = assertFailsWith { player.release() }

        assertSame(boom, thrown)
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(1, engine.disposeCount, "a failing release left the engine undisposed")
        assertEquals(listOf("release", "dispose"), engine.freeLog)
        player.release()
        assertEquals(1, engine.disposeCount)
    }

    @Test
    fun `a dispose that throws is rethrown by release and the player is still Idle and released`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        val boom = IllegalStateException("dispose failed")
        engine.disposeFailure = boom

        val thrown: IllegalStateException = assertFailsWith { player.release() }

        assertSame(boom, thrown)
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(1, engine.disposeCount)
        player.release()
        assertEquals(1, engine.disposeCount, "a second release disposed again")
    }

    @Test
    fun `a release and a dispose that both throw on the deferred path are swallowed and dispose still runs once`() = runTest {
        val engine = RecordingPlaybackEngine().apply {
            loadDelayMs = Long.MAX_VALUE
            unwindDelayMs = 500L
        }
        val player: AudioPlayer = newPlayer(engine)
        val loading: Job = launch { player.prepare(source) }
        runCurrent()
        player.release()
        engine.releaseFailure = IllegalStateException("deferred release failed")
        engine.disposeFailure = IllegalStateException("deferred dispose failed")

        advanceTimeBy(500L)
        runCurrent() // a failure that escaped the deferred action would fail the test here

        assertTrue(loading.isCompleted)
        assertEquals(1, engine.disposeCount, "dispose must run even when the deferred release throws")
        assertEquals(listOf("release", "dispose"), engine.freeLog)
        assertEquals(PlayerState.Idle, player.stateFlow.value)
    }
}
