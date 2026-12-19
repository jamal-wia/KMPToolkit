package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.PlaybackRefusedException as VideoRefusedException
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The clauses of `PlaybackEngineContractTest` of `kmptoolkit-audio-player` (PLAN 6.2), copied: a shared base class
 * cannot cross modules. Every clause runs for each kind of source, over [FakeVideoPlaybackEngine].
 */
class VideoBackedEngineContractTest {

    private fun forEachSource(body: suspend CoroutineScope.(source: AudioSource) -> Unit) {
        for (source in ALL_SOURCES) {
            try {
                runBlocking { withTimeout(HANG_BOUND_MS) { body(source) } }
            } catch (failure: Throwable) {
                throw AssertionError("source=$source: ${failure.message}", failure)
            }
        }
    }

    @Test
    fun `release is idempotent and safe after a failed load`() = forEachSource { source: AudioSource ->
        val video = ScriptedVideoEngine().also { it.onLoad = { throw IllegalStateException("bad file") } }
        val engine: PlaybackEngine = bridgeOver(video)

        assertFailsWith<Mapped> { engine.load(source) }
        engine.release()
        engine.release()

        assertEquals(2, video.releaseCount.get())
        assertNothingLoaded(engine, video)
    }

    @Test
    fun `load after release works`() = forEachSource { source: AudioSource ->
        val video = FakeVideoPlaybackEngine(durationMs = 3_000L)
        val scripted = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val scriptedEngine: PlaybackEngine = bridgeOver(scripted)
        engine.load(source)
        engine.release()
        scriptedEngine.load(source)
        scriptedEngine.release()
        assertNothingLoaded(scriptedEngine, scripted)

        engine.load(source)
        engine.start()
        scriptedEngine.load(source)

        assertEquals(2, video.loadedSources.size)
        assertTrue(video.isPlaying)
        assertEquals(3_000L, engine.durationMs())
        assertTrue(scripted.holdsSource)
    }

    @Test
    fun `a cancelled load that would never complete returns and leaves nothing loaded`() =
        forEachSource { source: AudioSource ->
            val video = ScriptedVideoEngine()
            val entered = CompletableDeferred<Unit>()
            val unwound = CompletableDeferred<Unit>()
            video.onLoad = {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    unwound.complete(Unit)
                }
            }
            val engine: PlaybackEngine = bridgeOver(video)

            val job = launch(Dispatchers.Default) { engine.load(source) }
            entered.await()
            job.cancelAndJoin()
            unwound.await()
            engine.release()

            assertEquals(1, video.releaseCount.get())
            assertTrue(job.isCancelled)
            assertNothingLoaded(engine, video)
        }

    @Test
    fun `no listener call after the listener is detached and release returned`() =
        forEachSource { source: AudioSource ->
            val video = FakeVideoPlaybackEngine(durationMs = 500L)
            val engine: PlaybackEngine = bridgeOver(video)
            val listener = RecordingListener()
            engine.setListener(listener)
            engine.load(source)
            // The order the player uses in release().
            engine.setListener(null)
            engine.release()

            video.completePlayback()
            video.failPlayback(RuntimeException("late"))
            video.reportBuffering(true)

            assertTrue(listener.events.isEmpty(), "heard: ${listener.events}")
        }

    @Test
    fun `a start the video engine refuses is reported as an audio refusal`() =
        forEachSource { source: AudioSource ->
            val video = FakeVideoPlaybackEngine(durationMs = 500L)
            val engine: PlaybackEngine = bridgeOver(video)
            val listener = RecordingListener()
            engine.setListener(listener)
            engine.load(source)
            video.startRefusal = VideoRefusedException("domain", 3L)

            engine.start()

            assertEquals(listOf("refused domain 3"), listener.events.toList())
        }

    @Test
    fun `wrong state transport and settings calls do not throw`() = forEachSource { _: AudioSource ->
        val engine: PlaybackEngine = bridgeOver(FakeVideoPlaybackEngine())

        engine.start()
        engine.pause()
        engine.seekTo(-1L)
        engine.seekTo(Long.MAX_VALUE)
        engine.setSpeed(2f)
        engine.setVolume(0f)
        engine.setLooping(true)
        engine.release()
        engine.start()
        engine.pause()
    }

    @Test
    fun `getters return zero when unknown`() = forEachSource { _: AudioSource ->
        val video: VideoPlaybackEngine = FakeVideoPlaybackEngine(durationMs = 0L)
        val engine: PlaybackEngine = bridgeOver(video)

        assertEquals(0L, engine.durationMs())
        assertEquals(0L, engine.positionMs())
    }

    @Test
    fun `volume and looping work in any state`() = forEachSource { source: AudioSource ->
        val video = FakeVideoPlaybackEngine()
        val engine: PlaybackEngine = bridgeOver(video)

        engine.setVolume(0.5f)
        engine.setLooping(true)
        assertEquals(0.5f, video.appliedVolume)
        assertTrue(video.isLooping)

        engine.load(source)
        engine.setVolume(0.25f)
        engine.setLooping(false)
        assertEquals(0.25f, video.appliedVolume)
        assertTrue(!video.isLooping)

        engine.release()
        engine.setVolume(1f)
        engine.setLooping(true)
        assertEquals(1f, video.appliedVolume)
        assertTrue(video.isLooping)
    }

    @Test
    fun `dispose after release is safe`() = forEachSource { source: AudioSource ->
        val video = FakeVideoPlaybackEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        engine.load(source)
        engine.release()

        engine.dispose()
        engine.dispose()

        assertEquals(1, video.disposeCount)
    }
}
