package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Adversarial round 2, unit B, character lifecycle-chaos: tries to reopen the round 1 listener swap fix (B1, B2).
 *
 * Contract (PlaybackEngine.setListener): "Installs the callback sink for asynchronous events, replacing any previous
 * one. Passing `null` detaches"; D-9: an equal but distinct listener replaces the old one.
 */
class BridgeSwapChaosAdvB2Test {

    /** The n-th call into `setListener` of the video engine (1-based) parks at gate n, later calls pass. */
    private class GatedEngine(gateCount: Int) : VideoPlaybackEngine {
        val held: AtomicReference<VideoPlaybackEngineListener?> = AtomicReference(null)
        val seen: CopyOnWriteArrayList<VideoPlaybackEngineListener> = CopyOnWriteArrayList()
        val entered: List<CountDownLatch> = List(gateCount) { CountDownLatch(1) }
        val proceed: List<CountDownLatch> = List(gateCount) { CountDownLatch(1) }
        private val calls: AtomicInteger = AtomicInteger()

        override fun setListener(listener: VideoPlaybackEngineListener?) {
            val n: Int = calls.incrementAndGet()
            if (listener != null) seen += listener
            if (n <= entered.size) {
                entered[n - 1].countDown()
                check(proceed[n - 1].await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) { "gate $n never opened" }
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

    private fun permutations(items: List<Int>): List<List<Int>> =
        if (items.size <= 1) listOf(items) else items.flatMap { head: Int ->
            permutations(items - head).map { tail: List<Int> -> listOf(head) + tail }
        }

    /**
     * Three overlapping calls, each parked inside the video engine's own `setListener`, released in every one of the six
     * orders, with the last call a distinct listener, `null`, or the very instance of the first call. Whatever the order,
     * once all returned the video engine holds the last call's forwarder, which delivers once, and every other forwarder
     * it ever saw is silent.
     */
    @Test
    fun `three parked calls released in every order converge on the last one`() {
        for (lastKind in listOf("distinct", "null", "same-as-first")) {
            for (order: List<Int> in permutations(listOf(0, 1, 2))) {
                val label = "last=$lastKind order=$order"
                val video = GatedEngine(3)
                val engine = bridgeOver(video)
                val first = RecordingListener()
                val second = RecordingListener()
                val last: PlaybackEngineListener? = when (lastKind) {
                    "null" -> null
                    "same-as-first" -> first
                    else -> RecordingListener()
                }
                val listeners: List<PlaybackEngineListener?> = listOf(first, second, last)
                val threads: List<Thread> = listeners.mapIndexed { index: Int, listener: PlaybackEngineListener? ->
                    Thread { engine.setListener(listener) }.also { thread: Thread ->
                        thread.isDaemon = true
                        thread.start()
                        // the call is parked inside the video engine, so its forwarder is already published
                        assertTrue(video.entered[index].await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "$label: call $index")
                    }
                }
                for (index: Int in order) {
                    video.proceed[index].countDown()
                }
                threads.forEach { it.join(HANG_BOUND_MS) }
                assertTrue(threads.none { it.isAlive }, "$label: a setListener call hangs")
                val recorders: List<RecordingListener> =
                    listOfNotNull(first, second, last as? RecordingListener).distinct()
                val installed: VideoPlaybackEngineListener? = video.held.get()
                if (last == null) {
                    assertNull(installed, "$label: the video engine holds a forwarder after the last call detached")
                } else {
                    installed!!.onCompleted()
                    assertEquals(1, (last as RecordingListener).events.size, "$label: the last listener must hear it once")
                    assertEquals(1, recorders.sumOf { it.events.size }, "$label: a replaced listener heard the event too")
                }
                // control that the check can fail: every forwarder ever installed is fired; only the live one may deliver
                val before: Int = recorders.sumOf { it.events.size }
                video.seen.distinct().forEach { forwarder: VideoPlaybackEngineListener -> forwarder.onBufferingChanged(true) }
                val delivered: Int = recorders.sumOf { it.events.size } - before
                assertEquals(if (last == null) 0 else 1, delivered, "$label: forwarders other than the live one delivered")
                assertTrue(video.seen.size >= 3 - (if (last == null) 1 else 0), "$label: control: forwarders were installed")
            }
        }
    }

    /**
     * The video engine reports synchronously from inside its own `setListener`, on the forwarder being installed, and
     * the listener answers by replacing itself from inside the callback; the engine stores the forwarder it was given
     * only after the callback returned (a legal, nasty order). The video engine must end up holding the second one.
     */
    @Test
    fun `a listener that replaces itself from inside a callback during the install wins`() {
        class ReportingEngine : VideoPlaybackEngine {
            val held: AtomicReference<VideoPlaybackEngineListener?> = AtomicReference(null)
            val reportOnNextInstall: AtomicInteger = AtomicInteger(1)
            val installs: AtomicInteger = AtomicInteger()
            override fun setListener(listener: VideoPlaybackEngineListener?) {
                installs.incrementAndGet()
                if (listener != null && reportOnNextInstall.getAndSet(0) == 1) listener.onCompleted()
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

        val video = ReportingEngine()
        val engine = bridgeOver(video)
        val second = RecordingListener()
        val firstEvents: AtomicInteger = AtomicInteger()
        val first = object : PlaybackEngineListener {
            override fun onCompleted() {
                firstEvents.incrementAndGet()
                engine.setListener(second)
            }
            override fun onFailed(cause: Throwable) = Unit
            override fun onBufferingChanged(isBuffering: Boolean) = Unit
        }
        engine.setListener(first)
        assertEquals(1, firstEvents.get(), "the event reported while installing was lost")
        val installed: VideoPlaybackEngineListener = video.held.get() ?: error("the video engine holds no forwarder")
        installed.onCompleted()
        assertEquals(listOf("completed"), second.events.toList(), "the replacing listener is not the one installed")
        assertEquals(1, firstEvents.get(), "the replaced listener heard an event after it was replaced")
        assertTrue(video.installs.get() in 2..4, "installs=${video.installs.get()}: the swap must settle in a few steps")
        assertSame(installed, video.held.get())
    }
}
