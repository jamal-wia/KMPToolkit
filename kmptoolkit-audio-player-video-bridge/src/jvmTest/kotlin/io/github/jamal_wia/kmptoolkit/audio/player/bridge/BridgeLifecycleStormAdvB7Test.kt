package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.testsupport.stateCell
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Adversarial round 7, unit B, character concurrency-storm: seeded rounds in which several threads drive one real player
 * over the bridge (prepare of a file and of an asset, transport, unload, and `release` itself from every thread at
 * random points) while a reporter thread fires engine events.
 *
 * Sentences: PlaybackEngine.dispose "Called exactly once, from `AudioPlayer.release()`, after the last release ...;
 * nothing is called afterwards"; "Any method may be called from any thread ... never two at once". Controls: calls were
 * counted, asset loads reached the loader, events were delivered, and the overlap detector is shown to fire in
 * [BridgePlayerOverlapStormAdvB7Test].
 */
class BridgeLifecycleStormAdvB7Test {

    private class GuardEngine(private val loadYields: Int = 1) : VideoPlaybackEngine {
        /** Names of the calls inside the engine right now; entered and left atomically, so a partner is never missed. */
        private val running: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
        val calls: AtomicInteger = AtomicInteger()
        val disposeCount: AtomicInteger = AtomicInteger()
        val afterDispose: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        val overlaps: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        var disposed: Boolean by stateCell(false)
        var held: VideoPlaybackEngineListener? by stateCell(null)

        /**
         * `release()` of the player detaches the listener while a load still runs (reported separately, suspect R7-S2:
         * adversarial/B/suspects/r7-S2.kt); that one pair is counted apart so the rest of the storm is still judged.
         */
        val detachDuringLoad: AtomicInteger = AtomicInteger()

        private fun enter(name: String) {
            if (disposed) afterDispose += name
            calls.incrementAndGet()
            val before: List<String> = running.getAndUpdate { it + name }
            if (before.isEmpty()) return
            val known: Set<String> = setOf("load", "setListener")
            if (name in known && before.all { it in known } && name != before.first()) {
                detachDuringLoad.incrementAndGet()
            } else {
                overlaps += "$name while $before on ${Thread.currentThread().name}"
            }
        }

        private fun leave(name: String) {
            running.update { it - name }
        }

        private inline fun <T> counted(name: String, body: () -> T): T {
            enter(name)
            try {
                Thread.yield()
                return body()
            } finally {
                leave(name)
            }
        }

        override fun setListener(listener: VideoPlaybackEngineListener?) = counted("setListener") { held = listener }

        override suspend fun load(source: VideoSource) {
            enter("load")
            try {
                repeat(loadYields) { yield() }
            } finally {
                leave("load")
            }
        }

        override fun start() = counted("start") { }
        override fun pause() = counted("pause") { }
        override fun seekTo(positionMs: Long) = counted("seekTo") { }
        override fun setSpeed(speed: Float) = counted("setSpeed") { }
        override fun setVolume(volume: Float) = counted("setVolume") { }
        override fun setLooping(looping: Boolean) = counted("setLooping") { }
        override fun durationMs(): Long = 5_000L
        override fun positionMs(): Long = 1_000L
        override fun bufferedPositionMs(): Long = 0L
        override fun release() = counted("release") { }

        override fun dispose() {
            counted("dispose") { disposeCount.incrementAndGet() }
            disposed = true
        }
    }

    private class QuickLoader(val lookups: AtomicInteger) : ClassLoader(null) {
        override fun getResource(name: String): URL? {
            lookups.incrementAndGet()
            Thread.yield()
            return null
        }
    }

    @Test
    fun `seeded rounds of threads calling release and every other player call dispose once last and never overlap`() =
        storm(seedBase = 70_000L, loadTimeout = Duration.INFINITE, loadYields = 1)

    /** The same storm with a load that outlives a 1 ms deadline, so the timeout path races the other threads. */
    @Test
    fun `the same storm under a one millisecond load deadline`() =
        storm(seedBase = 71_000L, loadTimeout = 1.milliseconds, loadYields = 200)

    private fun storm(seedBase: Long, loadTimeout: Duration, loadYields: Int) {
        val rounds = 120
        val threads = 4
        val steps = 14
        val lookups = AtomicInteger()
        val totalCalls = AtomicInteger()
        val delivered = AtomicInteger()
        for (round in 1..rounds) {
            val seed = seedBase + round
            val video = GuardEngine(loadYields)
            val player: AudioPlayer = createAudioPlayer(
                engine = bridgeOver(video, classLoader = QuickLoader(lookups)),
                config = AudioPlayerConfig(loadTimeout = loadTimeout, positionUpdateIntervalMs = 1L),
                coroutineContext = Dispatchers.Default,
            )
            val stop = AtomicInteger()
            val reporter = Thread {
                val random = Random(seed)
                while (stop.get() == 0) {
                    val target: VideoPlaybackEngineListener? = video.held
                    if (target != null) {
                        when (random.nextInt(3)) {
                            0 -> target.onCompleted()
                            1 -> target.onBufferingChanged(random.nextBoolean())
                            else -> target.onFailed(IllegalStateException("engine broke"))
                        }
                        delivered.incrementAndGet()
                    }
                    Thread.yield()
                }
            }
            reporter.isDaemon = true
            reporter.start()
            val barrier = CyclicBarrier(threads)
            try {
                runBlocking {
                    withTimeout(HANG_BOUND_MS) {
                        List(threads) { t: Int ->
                            launch(Dispatchers.Default) {
                                val random = Random(seed * 31 + t)
                                runCatching { barrier.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS) }
                                repeat(steps) {
                                    try {
                                        when (random.nextInt(9)) {
                                            0 -> player.prepare(AudioSource.File("/tmp/none/$round.mp3"))
                                            1 -> player.prepare(AudioSource.Asset("a/$round.mp3"))
                                            2 -> player.play()
                                            3 -> player.pause()
                                            4 -> player.seekTo(random.nextLong(0, 9_000))
                                            5 -> player.unload()
                                            6 -> player.stop()
                                            7 -> if (random.nextInt(4) == 0) player.release()
                                            else -> player.setVolume(random.nextFloat())
                                        }
                                    } catch (_: Exception) {
                                        // a refused or cancelled call is fine; the engine's view is what is judged
                                    }
                                    yield()
                                }
                            }
                        }.forEach { it.join() }
                    }
                }
            } finally {
                stop.set(1)
                reporter.join(HANG_BOUND_MS)
            }
            player.release()
            player.release()
            assertEquals(1, video.disposeCount.get(), "seed=$seed: dispose must be forwarded exactly once")
            assertEquals(emptyList(), video.afterDispose.toList(), "seed=$seed: the engine was called after dispose")
            assertEquals(emptyList(), video.overlaps.toList(), "seed=$seed: two engine calls ran at once")
            totalCalls.addAndGet(video.calls.get())
        }
        assertTrue(totalCalls.get() > rounds * 4, "control: the rounds reached the engine (${totalCalls.get()} calls)")
        assertTrue(lookups.get() > 20, "control: asset prepares reached the loader (${lookups.get()})")
        assertTrue(delivered.get() > rounds, "control: the reporter delivered events (${delivered.get()})")
    }
}
