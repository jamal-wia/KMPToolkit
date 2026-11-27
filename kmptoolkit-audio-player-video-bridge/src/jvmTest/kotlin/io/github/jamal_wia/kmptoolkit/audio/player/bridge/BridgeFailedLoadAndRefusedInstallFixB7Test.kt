package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.testsupport.stateCell
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Round 7 fix of R7-S1 and R7-S3, adjacent cases of the same invariants.
 *
 * Sentences: PlaybackEngine.load "discarding anything loaded before" and "must leave nothing playable behind" (a load
 * that ends before the video engine is reached still discards the source before it; a release that throws does not
 * hide the failure of the load; a load that succeeds does not release more than the video engine's own load does);
 * bridge KDoc "the engine holds no live forwarder until a later call installs one" (a refused install is dead whatever
 * the video engine stored, also for an `Error`, and a later call installs a live one).
 */
class BridgeFailedLoadAndRefusedInstallFixB7Test {

    @Test
    fun `a release that throws does not replace the failure of a refused load`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.File("/tmp/none/first.mp3")) } }
        video.onRelease = { throw IllegalStateException("release refused") }

        val failure: Mapped = assertFailsWith {
            runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.Asset("/ ")) } }
        }

        assertTrue(failure.message.orEmpty().contains("blank"), "the load's own failure is reported: ${failure.message}")
        assertEquals(1, video.releaseCount.get(), "control: the refused load did try to release the video engine")
    }

    @Test
    fun `a load that succeeds adds no release of its own`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.File("/tmp/none/a.mp3")) } }
        runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.Asset("b.mp3")) } }
        assertEquals(0, video.releaseCount.get(), "a successful load released the video engine")
        assertTrue(video.holdsSource, "control: the second load reached the video engine")
        assertEquals(2, video.loaded.size)
    }

    @Test
    fun `a load refused with nothing loaded before leaves nothing loaded`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        assertFailsWith<Mapped> {
            runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.Asset("//")) } }
        }
        assertNothingLoaded(engine, video)
        assertFalse(video.loaded.isNotEmpty(), "control: the refused load never reached the video engine")
    }

    private class StoresThenThrowsVideo(private val failure: () -> Throwable) : VideoPlaybackEngine {
        var held: VideoPlaybackEngineListener? by stateCell(null)
        var failNext: Boolean by stateCell(false)

        override fun setListener(listener: VideoPlaybackEngineListener?) {
            held = listener
            if (failNext) {
                failNext = false
                throw failure()
            }
        }

        override suspend fun load(source: VideoSource) = Unit
        override fun start() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setLooping(looping: Boolean) = Unit
        override fun durationMs(): Long = 0L
        override fun positionMs(): Long = 0L
        override fun bufferedPositionMs(): Long = 0L
        override fun release() = Unit
        override fun dispose() = Unit
    }

    @Test
    fun `an Error from a refused install also leaves its forwarder dead`() {
        val video = StoresThenThrowsVideo { AssertionError("refused with an Error") }
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = RecordingListener()
        video.failNext = true
        assertFailsWith<AssertionError> { engine.setListener(listener) }
        val stored: VideoPlaybackEngineListener = video.held ?: error("control: the video engine stored the forwarder")
        stored.onCompleted()
        assertEquals(emptyList(), listener.events.toList(), "a forwarder of a refused install delivered")
    }

    @Test
    fun `a refused install kills the replaced forwarder and the next install is live`() {
        val video = StoresThenThrowsVideo { IllegalStateException("refused") }
        val engine: PlaybackEngine = bridgeOver(video)
        val first = RecordingListener()
        val second = RecordingListener()
        val third = RecordingListener()
        engine.setListener(first)
        val firstForwarder: VideoPlaybackEngineListener = video.held ?: error("control: first forwarder stored")
        video.failNext = true
        assertFailsWith<IllegalStateException> { engine.setListener(second) }
        val secondForwarder: VideoPlaybackEngineListener = video.held ?: error("control: second forwarder stored")

        firstForwarder.onCompleted()
        secondForwarder.onCompleted()
        assertEquals(emptyList(), first.events.toList(), "the replaced forwarder delivered")
        assertEquals(emptyList(), second.events.toList(), "the refused forwarder delivered")

        engine.setListener(third)
        video.held!!.onCompleted()
        assertEquals(listOf("completed"), third.events.toList(), "a later call must install a live forwarder")
    }

    @Test
    fun `a refused detach is harmless`() {
        val video = StoresThenThrowsVideo { IllegalStateException("refused") }
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = RecordingListener()
        engine.setListener(listener)
        val forwarder: VideoPlaybackEngineListener = video.held ?: error("control: forwarder stored")
        video.failNext = true
        assertFailsWith<IllegalStateException> { engine.setListener(null) }
        forwarder.onCompleted()
        assertEquals(emptyList(), listener.events.toList(), "the detached listener was called")
    }
}
