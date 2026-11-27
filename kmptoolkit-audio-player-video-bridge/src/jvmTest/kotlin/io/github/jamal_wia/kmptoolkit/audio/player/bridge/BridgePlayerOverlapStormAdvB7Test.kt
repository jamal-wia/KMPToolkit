package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.RepeatMode
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.testsupport.stateCell
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Adversarial round 7, unit B, characters concurrency-storm + contract-lawyer: the real player over the bridge, driven
 * from several threads at once while a reporter thread fires engine events.
 *
 * Sentence (PlaybackEngine KDoc): "Any method may be called from any thread ... never two at once." Every engine call
 * except the two cheap reads is counted while it runs; two at once is a violation. Controls: the storm really reached
 * the engine (calls counted, loads reached, events delivered).
 */
class BridgePlayerOverlapStormAdvB7Test {

    private class OverlapEngine : VideoPlaybackEngine {
        val inside: AtomicInteger = AtomicInteger()
        val highest: AtomicInteger = AtomicInteger()
        val calls: AtomicInteger = AtomicInteger()
        val loads: AtomicInteger = AtomicInteger()
        val overlaps: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()

        var held: VideoPlaybackEngineListener? by stateCell(null)

        private inline fun <T> counted(name: String, body: () -> T): T {
            val now: Int = inside.incrementAndGet()
            calls.incrementAndGet()
            highest.accumulateAndGet(now, ::maxOf)
            if (now > 1) overlaps += "$name overlapped on ${Thread.currentThread().name}"
            try {
                Thread.yield()
                return body()
            } finally {
                inside.decrementAndGet()
            }
        }

        override fun setListener(listener: VideoPlaybackEngineListener?) = counted("setListener") { this.held = listener }

        override suspend fun load(source: VideoSource) {
            loads.incrementAndGet()
            val now: Int = inside.incrementAndGet()
            highest.accumulateAndGet(now, ::maxOf)
            if (now > 1) overlaps += "load overlapped on ${Thread.currentThread().name}"
            try {
                yield()
            } finally {
                inside.decrementAndGet()
            }
        }

        val startEntered: CountDownLatch = CountDownLatch(1)
        val startMayLeave: CountDownLatch = CountDownLatch(1)
        var parkStart: Boolean by stateCell(false)

        override fun start() = counted("start") {
            if (parkStart) {
                startEntered.countDown()
                check(startMayLeave.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) { "start was never released" }
            }
        }
        override fun pause() = counted("pause") { }
        override fun seekTo(positionMs: Long) = counted("seekTo") { }
        override fun setSpeed(speed: Float) = counted("setSpeed") { }
        override fun setVolume(volume: Float) = counted("setVolume") { }
        override fun setLooping(looping: Boolean) = counted("setLooping") { }
        override fun durationMs(): Long = 5_000L
        override fun positionMs(): Long = 1_000L
        override fun bufferedPositionMs(): Long = 0L
        override fun release() = counted("release") { }
        override fun dispose() = counted("dispose") { }
    }

    @Test
    fun `a multi thread storm of player calls and engine events never puts two calls into the engine at once`() {
        val threads = 6
        val stepsPerThread = 700
        val seed = 7_001L
        val video = OverlapEngine()
        val player: AudioPlayer = createAudioPlayer(
            engine = bridgeOver(video),
            config = AudioPlayerConfig(loadTimeout = Duration.INFINITE, positionUpdateIntervalMs = 1L),
            coroutineContext = Dispatchers.Default,
        )
        val stop = AtomicBoolean(false)
        val delivered = AtomicInteger()
        val reporter = Thread {
            val random = Random(seed)
            while (!stop.get()) {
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
        try {
            runBlocking {
                withTimeout(HANG_BOUND_MS * 3) {
                    val jobs = List(threads) { t: Int ->
                        launch(Dispatchers.Default) {
                            val random = Random(seed * 31 + t)
                            repeat(stepsPerThread) { step: Int ->
                                try {
                                    // only thread 0 prepares: concurrent prepares supersede each other before they load
                                    val op: Int = if (t == 0) random.nextInt(3) else 2 + random.nextInt(9)
                                    when (op) {
                                        0, 1 -> player.prepare(AudioSource.File("/tmp/none/$t-$step.mp3"))
                                        2 -> player.play()
                                        3 -> player.pause()
                                        4 -> player.stop()
                                        5 -> player.seekTo(random.nextLong(0, 9_000))
                                        6 -> player.setPlaybackSpeed(random.nextFloat() * 3f)
                                        7 -> player.setVolume(random.nextFloat())
                                        8 -> player.setRepeatMode(RepeatMode.entries[random.nextInt(RepeatMode.entries.size)])
                                        9 -> player.seekForward(1_000L)
                                        else -> player.unload()
                                    }
                                } catch (_: Exception) {
                                    // a refused call is allowed; only overlap inside the engine is judged here
                                }
                                if (step % 8 == 0) yield()
                            }
                        }
                    }
                    jobs.forEach { it.join() }
                }
            }
        } finally {
            stop.set(true)
            reporter.join(HANG_BOUND_MS)
            player.release()
        }
        assertTrue(video.calls.get() > 150, "control: the storm reached the engine (${video.calls.get()} calls)")
        assertTrue(video.loads.get() > 10, "control: loads reached the engine (${video.loads.get()})")
        assertTrue(delivered.get() > 20, "control: the reporter delivered events (${delivered.get()})")
        assertEquals(emptyList(), video.overlaps.toList().take(5), "seed=$seed: two engine calls ran at once (highest=${video.highest.get()})")
    }

    /** Control: the detector reports two calls that really overlap, so a clean storm result means something. */
    @Test
    fun `control the overlap detector reports two engine calls that run at once`() {
        val video = OverlapEngine()
        video.parkStart = true
        val first = Thread { video.start() }
        first.isDaemon = true
        first.start()
        try {
            assertTrue(video.startEntered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "start never entered")
            video.pause()
        } finally {
            video.startMayLeave.countDown()
            first.join(HANG_BOUND_MS)
        }
        assertEquals(2, video.highest.get(), "control: the detector missed a real overlap")
        assertEquals(1, video.overlaps.size, "control: exactly the pause overlapped")
    }
}
