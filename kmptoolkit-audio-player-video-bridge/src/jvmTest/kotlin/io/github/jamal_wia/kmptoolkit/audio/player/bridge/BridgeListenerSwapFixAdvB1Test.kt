package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Adversarial round 1, unit B, fixer tests next to the breaker's `BridgeSuspectsAdvB1Test`. The invariant:
 * `PlaybackEngine.setListener` "Installs the callback sink for asynchronous events, replacing any previous one", so
 * whatever the interleaving of overlapping calls, the video engine ends up holding the forwarder of the call that
 * linearised last, a replaced listener hears nothing once its replacement returned, and `null` detaches.
 */
class BridgeListenerSwapFixAdvB1Test {

    /** The first `setListener` call into the video engine waits at a gate before it stores, later calls pass. */
    private class FirstCallGatedEngine : VideoPlaybackEngine {
        val held: AtomicReference<VideoPlaybackEngineListener?> = AtomicReference(null)
        val entered: CountDownLatch = CountDownLatch(1)
        val proceed: CountDownLatch = CountDownLatch(1)
        private val calls: AtomicInteger = AtomicInteger()

        override fun setListener(listener: VideoPlaybackEngineListener?) {
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                check(proceed.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) { "gate never opened" }
            }
            held.set(listener)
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
    }

    /** A stalled call 1 over a later `setListener(null)`: the stale install must not undo the detach. */
    @Test
    fun `a stalled install does not undo a later detach`() {
        val video = FirstCallGatedEngine()
        val engine = bridgeOver(video)
        val listener = RecordingListener()
        val first = Thread { engine.setListener(listener) }
        first.start()
        assertTrue(video.entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "first call never reached video")
        engine.setListener(null)
        video.proceed.countDown()
        first.join(HANG_BOUND_MS)
        assertTrue(!first.isAlive, "first setListener hang")
        assertNull(video.held.get(), "the video engine still holds a forwarder after setListener(null) returned")
        assertEquals(emptyList(), listener.events)
    }

    /** A stalled call 1 over two later calls: the video engine holds the last one, the replaced ones are silent. */
    @Test
    fun `a stalled install leaves the last of several calls installed and the replaced ones silent`() {
        val video = FirstCallGatedEngine()
        val engine = bridgeOver(video)
        val a = RecordingListener()
        val b = RecordingListener()
        val c = RecordingListener()
        val first = Thread { engine.setListener(a) }
        first.start()
        assertTrue(video.entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "first call never reached video")
        engine.setListener(b)
        val heldAfterB: VideoPlaybackEngineListener = video.held.get()!!
        engine.setListener(c)
        video.proceed.countDown()
        first.join(HANG_BOUND_MS)
        assertTrue(!first.isAlive, "first setListener hang")
        video.held.get()!!.onCompleted()
        assertEquals(listOf(0, 0, 1), listOf(a, b, c).map { it.events.size }, "events of a, b, c")
        // the forwarder b once held in the video engine is silent now
        heldAfterB.onCompleted()
        assertEquals(0, b.events.size, "a replaced listener heard an event after its replacement returned")
    }
}
