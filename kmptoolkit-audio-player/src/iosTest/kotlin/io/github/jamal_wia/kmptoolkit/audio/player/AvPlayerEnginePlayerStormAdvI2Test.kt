package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayerItem

/**
 * Unit I, round 2 (concurrency-storm): the public player on top of the real iOS engine, driven by three threads with a
 * seeded mix of every transport call and concurrent `prepare` calls. Claim: whatever the interleaving, `release()` ends
 * with nothing loaded and every session the engine ever polled has been torn down (its notification observers removed,
 * so nothing keeps its item reachable): the engine contract "The player never runs two loads on one engine at once"
 * and "release frees the loaded source".
 */
@OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class, ExperimentalNativeApi::class, NativeRuntimeApi::class)
class AvPlayerEnginePlayerStormAdvI2Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private suspend fun drainMain() {
        repeat(5) { withContext(Dispatchers.Main) { } }
    }

    @Test
    fun aSeededThreeThreadStormOnThePlayerEndsWithNothingLoadedAndEverySessionTornDown() = runPumped {
        var polledInAllRounds = 0
        repeat(ROUNDS) { round: Int -> polledInAllRounds += oneStorm(SEED + round * 100) }
        assertTrue(polledInAllRounds > 0, "control: the storms loaded at least one session in total")
    }

    /** Runs one storm; returns how many distinct sessions the engine polled (a thread timing decides how many). */
    private suspend fun CoroutineScope.oneStorm(seed: Int): Int {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val seen: MutableStateFlow<List<WeakReference<AVPlayerItem>>> = MutableStateFlow(emptyList())
        engine.itemStatusOf = { item: AVPlayerItem ->
            seen.update { known -> if (known.any { it.value == item }) known else known + WeakReference(item) }
            item.status
        }
        val player: AudioPlayer = createAudioPlayer(
            engine,
            AudioPlayerConfig(positionUpdateIntervalMs = 50L, loadTimeout = 5_000.milliseconds),
            Dispatchers.Default,
        )
        val prepares = AtomicInt(0)
        val where: MutableStateFlow<List<String>> = MutableStateFlow(List(WORKERS) { "idle" })
        val workers: List<Deferred<Unit>> = List(WORKERS) { worker: Int ->
            async(Dispatchers.Default) {
                val random = Random(seed + worker)
                repeat(OPS) { index: Int ->
                    val kind: Int = random.nextInt(12)
                    where.update { it.toMutableList().also { list -> list[worker] = "op $index kind $kind" } }
                    when (kind) {
                        0, 1, 2 -> {
                            prepares.addAndGet(1)
                            runCatching { player.prepare(AudioSource.File(movie.path)) }
                        }
                        3 -> player.play()
                        4 -> player.pause()
                        5 -> player.seekTo(random.nextLong(0L, 1_900L))
                        6 -> player.stop()
                        7 -> player.unload()
                        8 -> player.setPlaybackSpeed(1.5f)
                        9 -> player.setVolume(random.nextFloat())
                        10 -> player.replay()
                        else -> player.seekForward(250L)
                    }
                }
            }
        }
        try {
            kotlinx.coroutines.withTimeout(15_000L) { workers.awaitAll() }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("seed $seed: the storm hung; workers were at ${where.value}; hasPlayer=${engine.hasPlayer}, state=${player.stateFlow.value}")
        }
        assertTrue(prepares.value >= WORKERS, "control: the storm prepared sources (${prepares.value})")
        where.value = listOf("workers done; calling release")
        val releasing: Deferred<Unit> = async(Dispatchers.Default) { player.release() }
        try {
            kotlinx.coroutines.withTimeout(10_000L) { releasing.await() }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("seed $seed: player.release() hung; hasPlayer=${engine.hasPlayer}, state=${player.stateFlow.value}, tearDowns=${tearDowns.value}")
        }
        awaitCondition("the engine to hold nothing after release (seed $seed)") { !engine.hasPlayer }
        drainMain()
        val polledItems: List<WeakReference<AVPlayerItem>> = seen.value
        assertFalse(engine.hasPlayer, "seed $seed: a session stayed loaded after release()")
        awaitCondition("one teardown per polled session (seed $seed)") { tearDowns.value >= polledItems.size }
        repeat(4) {
            GC.collect()
            drainMain()
        }
        val retained: Int = polledItems.count { it.value != null }
        assertEquals(0, retained, "seed $seed: $retained of ${polledItems.size} polled items are still reachable after release (a session leaked)")
        return polledItems.size
    }

    private companion object {
        const val SEED: Int = 20_271_129
        const val WORKERS: Int = 3
        const val OPS: Int = 30
        const val ROUNDS: Int = 3
    }
}
