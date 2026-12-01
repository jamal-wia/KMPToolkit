package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.RepeatMode
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adversarial round 5, unit B, character hostile-engine: seeded fault injection. A video engine whose every call may throw
 * a `RuntimeException` and may report a failure, a completion or a stall from inside the call, under a class loader that
 * may throw too, driven through the real player over the bridge by random operations.
 *
 * Sentences checked: PlaybackEngine "If a method throws anyway, the player settles instead of wedging: a failing prepare
 * step ends in Error; release() leaves the player Idle and disposed, then rethrows; unload() leaves it Idle, then
 * rethrows" and "dispose frees what the engine keeps across sources, exactly once, last" ("nothing is called afterwards"):
 * whatever the engine does, no player call hangs, the engine is disposed exactly once and is never called after that, and
 * a released player is Idle.
 */
class BridgeHostileFuzzAdvB5Test {

    private class ChaosVideo(private val random: Random) : VideoPlaybackEngine {
        private val listener: AtomicReference<VideoPlaybackEngineListener?> = AtomicReference(null)
        val log: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        val thrown: AtomicInteger = AtomicInteger()
        val reported: AtomicInteger = AtomicInteger()
        val disposeCount: AtomicInteger = AtomicInteger()
        val armed: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false)

        // Only the worker thread calls these (the position poll's reads below take no random numbers), so the seeded sequence is deterministic.
        private fun chaos(name: String, throwChance: Int = 12, reportChance: Int = 12) {
            log += name
            if (random.nextInt(100) < reportChance) {
                val l: VideoPlaybackEngineListener? = listener.get()
                if (l != null) {
                    reported.incrementAndGet()
                    when (random.nextInt(3)) {
                        0 -> l.onFailed(IllegalStateException("reported inside $name"))
                        1 -> l.onCompleted()
                        else -> l.onBufferingChanged(random.nextBoolean())
                    }
                }
            }
            if (random.nextInt(100) < throwChance) {
                thrown.incrementAndGet()
                throw IllegalStateException("thrown by $name")
            }
        }

        override fun setListener(listener: VideoPlaybackEngineListener?) {
            if (armed.get() && random.nextInt(100) < 15) {
                thrown.incrementAndGet()
                log += "setListener-threw"
                throw IllegalStateException("thrown by setListener")
            }
            this.listener.set(listener)
            log += "setListener"
        }

        override suspend fun load(source: VideoSource) = chaos("load", throwChance = 25, reportChance = 0)
        override fun start() = chaos("start")
        override fun pause() = chaos("pause")
        override fun seekTo(positionMs: Long) = chaos("seekTo")
        override fun setSpeed(speed: Float) = chaos("setSpeed")
        override fun setVolume(volume: Float) = chaos("setVolume")
        override fun setLooping(looping: Boolean) = chaos("setLooping")
        // The position poll reads these from another thread, so they take no part in the seeded sequence.
        override fun durationMs(): Long { log += "durationMs"; return 4_000L }
        override fun positionMs(): Long { log += "positionMs"; return 1_000L }
        override fun bufferedPositionMs(): Long = 0L
        override fun release() = chaos("release")
        override fun dispose() {
            disposeCount.incrementAndGet()
            log += "dispose"
            if (random.nextInt(100) < 20) {
                thrown.incrementAndGet()
                throw IllegalStateException("thrown by dispose")
            }
        }
    }

    /** Throws for some names, answers null (a miss) for the rest. */
    private class ChaosLoader(private val random: Random) : ClassLoader(null) {
        override fun getResource(name: String): java.net.URL? {
            when (random.nextInt(6)) {
                0 -> throw IllegalStateException("loader failure for $name")
                1 -> throw java.util.concurrent.CancellationException("loader cancelled itself for $name")
                2 -> throw StackOverflowError()
            }
            return null
        }
    }

    private val injectedThrows: AtomicInteger = AtomicInteger()
    private val injectedReports: AtomicInteger = AtomicInteger()

    private fun runSeed(seed: Long): String? {
        val random = Random(seed)
        val video = ChaosVideo(Random(seed + 1))
        val player: AudioPlayer = createAudioPlayer(
            engine = bridgeOver(video, classLoader = ChaosLoader(Random(seed + 2)), mapFailure = { it }),
            config = AudioPlayerConfig(loadTimeout = Duration.INFINITE, positionUpdateIntervalMs = 15L),
        )
        video.armed.set(true)
        val ops = AtomicInteger()
        val finished = CountDownLatch(1)
        val worker = Thread({
            try {
                repeat(25) {
                    ops.incrementAndGet()
                    try {
                        when (random.nextInt(11)) {
                            0, 1 -> runBlocking {
                                withTimeoutOrNull(HANG_BOUND_MS) {
                                    player.prepare(
                                        when (random.nextInt(3)) {
                                            0 -> AudioSource.Asset("a${random.nextInt(5)}.mp3")
                                            1 -> AudioSource.File("/none/${random.nextInt(5)}.mp3")
                                            else -> AudioSource.Remote("https://example.test/${random.nextInt(5)}.mp3")
                                        },
                                    )
                                }
                            }
                            2 -> player.play()
                            3 -> player.pause()
                            4 -> player.seekTo(random.nextLong(0L, 6_000L))
                            5 -> player.setPlaybackSpeed(0.5f + random.nextInt(8) * 0.25f)
                            6 -> player.setVolume(random.nextInt(11) / 10f)
                            7 -> player.setRepeatMode(RepeatMode.entries[random.nextInt(RepeatMode.entries.size)])
                            8 -> player.unload()
                            9 -> player.stop()
                            else -> player.replay()
                        }
                    } catch (_: Throwable) {
                        // the engine threw through the player: documented for unload and release, tolerated elsewhere
                    }
                }
                try {
                    player.release()
                } catch (_: Throwable) {
                    // release rethrows the engine's exception after it settled
                }
            } finally {
                finished.countDown()
            }
        }, "b5-fuzz-$seed").also { it.isDaemon = true }
        worker.start()
        val finishedInTime: Boolean = finished.await(60, TimeUnit.SECONDS)
        injectedThrows.addAndGet(video.thrown.get())
        injectedReports.addAndGet(video.reported.get())
        if (!finishedInTime) {
            return "seed $seed: hang after ${ops.get()} operations; worker at\n" + worker.stackTrace.joinToString("\n") { "  at $it" }
        }
        if (video.disposeCount.get() != 1) return "seed $seed: the engine was disposed ${video.disposeCount.get()} times"
        val afterDispose: List<String> = video.log.dropWhile { it != "dispose" }.drop(1)
        if (afterDispose.isNotEmpty()) return "seed $seed: the engine was called after dispose: $afterDispose"
        val state: PlayerState = player.stateFlow.value
        if (state != PlayerState.Idle) return "seed $seed: released player is $state"
        return null
    }

    @Test
    fun `sixty seeds of a hostile engine and a hostile loader never hang and always dispose once and last`() {
        val problems: MutableList<String> = mutableListOf()
        for (seed in 1L..60L) {
            runSeed(seed)?.let { problems += it }
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
        // control: the injection really happened, in the real runs
        assertTrue(injectedThrows.get() >= 100, "control: only ${injectedThrows.get()} engine calls threw")
        assertTrue(injectedReports.get() >= 50, "control: only ${injectedReports.get()} reports were made from inside calls")
        assertEquals(0, problems.size)
    }
}
