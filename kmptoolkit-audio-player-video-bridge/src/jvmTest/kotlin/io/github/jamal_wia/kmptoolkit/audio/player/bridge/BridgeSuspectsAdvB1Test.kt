package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Adversarial round 1, unit B (breaker `b-r1`, character catalogue): suspects against `VideoBackedPlaybackEngine`.
 */
class BridgeSuspectsAdvB1Test {

    /** A video engine whose [gateCall]-th `setListener` pauses before it stores (a thread descheduled mid-call). */
    private class GatedListenerEngine(private val gateCall: Int) : VideoPlaybackEngine {
        val installed: AtomicReference<VideoPlaybackEngineListener?> = AtomicReference(null)
        val entered: CountDownLatch = CountDownLatch(1)
        val proceed: CountDownLatch = CountDownLatch(1)
        private val calls: AtomicInteger = AtomicInteger()

        override fun setListener(listener: VideoPlaybackEngineListener?) {
            if (calls.incrementAndGet() == gateCall) {
                entered.countDown()
                check(proceed.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) { "gate never opened" }
            }
            installed.set(listener)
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

    private class CountingListener : PlaybackEngineListener {
        val completed: AtomicInteger = AtomicInteger()
        override fun onCompleted() {
            completed.incrementAndGet()
        }
        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
    }

    private fun raceTwoSetListeners(gated: Boolean): Pair<CountingListener, CountingListener> {
        val video = GatedListenerEngine(gateCall = if (gated) 1 else 0)
        val engine: PlaybackEngine = bridgeOver(video)
        val a = CountingListener()
        val b = CountingListener()
        val first = Thread { engine.setListener(a) }
        first.start()
        if (gated) assertTrue(video.entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "first call never reached video")
        else first.join(HANG_BOUND_MS)
        engine.setListener(b)
        video.proceed.countDown()
        first.join(HANG_BOUND_MS)
        assertTrue(!first.isAlive, "first setListener hang")
        video.installed.get()!!.onCompleted()
        return a to b
    }

    /**
     * PlaybackEngine.setListener: "Installs the callback sink for asynchronous events, replacing any previous one."
     * Two overlapping calls: whichever linearises last must be the one that hears; here the first call is stalled
     * inside the video engine's setListener while the second call runs and returns. After both returned, exactly one
     * of the two listeners must hear a completion.
     */
    @Test
    fun `two overlapping setListener calls leave one live listener`() {
        val (controlA, controlB) = raceTwoSetListeners(gated = false)
        assertEquals(0 to 1, controlA.completed.get() to controlB.completed.get(), "control: sequential order")

        val (a, b) = raceTwoSetListeners(gated = true)
        assertEquals(1, a.completed.get() + b.completed.get(), "a=${a.completed.get()} b=${b.completed.get()}: nobody hears")
    }

    /**
     * Re-installing the same listener never silences it: an event reported by the engine while `setListener(L)` runs
     * (the engine still holds the old forwarder) is delivered to L, which is the listener before and after.
     */
    @Test
    fun `an event during a same listener swap is not lost`() {
        val video = GatedListenerEngine(gateCall = 2)
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = CountingListener()
        engine.setListener(listener)
        val first: VideoPlaybackEngineListener = video.installed.get()!!
        val swap = Thread { engine.setListener(listener) }
        swap.start()
        assertTrue(video.entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "swap never reached video")
        first.onCompleted() // the video engine still delivers to the forwarder it holds
        val duringSwap: Int = listener.completed.get()
        video.proceed.countDown()
        swap.join(HANG_BOUND_MS)
        video.installed.get()!!.onCompleted()
        assertEquals(1, duringSwap, "the event reported during the swap was dropped")
        assertEquals(2, listener.completed.get(), "control: the new forwarder delivers")
    }
}
