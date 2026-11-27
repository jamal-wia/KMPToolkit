package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Round 4, unit B, character resource-starvation + contract-lawyer: the accounting of the shared lookup pool
 * (16 per engine, 64 per process, D-24/D-25).
 *
 * Contract sentences: VideoBackedPlaybackEngine KDoc "at most 16 threads per engine and 64 per process for all bridge
 * engines together ... a queued lookup that was cancelled never starts"; PlaybackEngine "Work it abandons frees its own
 * resources when it finishes".
 */
class BridgePoolAccountingAdvB4Test {

    /**
     * Names decide the outcome: `park*` ignores interrupts until [gate] opens; `throw*` throws a RuntimeException;
     * `error*` a StackOverflowError; `flag*` returns with the interrupt flag set; everything else returns at once.
     */
    private class MixedLoader(val gate: CountDownLatch) : ClassLoader(null) {
        val holding: AtomicInteger = AtomicInteger()
        val highest: AtomicInteger = AtomicInteger()
        val entered: AtomicInteger = AtomicInteger()

        override fun getResource(name: String): URL? {
            entered.incrementAndGet()
            when {
                name.startsWith("park") -> {
                    highest.accumulateAndGet(holding.incrementAndGet(), ::maxOf)
                    var tries = 0
                    while (tries++ < 3) {
                        try {
                            if (gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) break
                        } catch (_: InterruptedException) {
                            // a blocking call does not see the interrupt
                        }
                    }
                    holding.decrementAndGet()
                }
                name.startsWith("throw") -> throw IllegalStateException("loader failure $name")
                name.startsWith("error") -> throw StackOverflowError("loader error $name")
                name.startsWith("flag") -> Thread.currentThread().interrupt()
            }
            return null
        }
    }

    private fun waitUntil(condition: () -> Boolean): Boolean {
        val settle = CountDownLatch(1)
        var waited = 0L
        while (!condition() && waited < HANG_BOUND_MS) {
            settle.await(10, TimeUnit.MILLISECONDS)
            waited += 10
        }
        return condition()
    }

    /**
     * No permit leaks: after a long seeded mix of every way a lookup can end (returns, throws an exception, throws an
     * Error, returns with the interrupt flag set, cancelled while queued behind a saturated engine, cancelled while
     * parked and abandoned) the whole family capacity is usable again: four engines park 16 lookups each together
     * (64 holders, the documented process bound), and a fifth engine's load still queues behind them.
     */
    @Test
    fun `every way a lookup ends returns its permit so the full process capacity is usable afterwards`() {
        val perEngine: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE
        val perProcess: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_PROCESS
        val seed = 4_001L
        val random = Random(seed)
        val churnGate = CountDownLatch(1)
        val churnLoader = MixedLoader(churnGate)
        val churnEngines: List<PlaybackEngine> = List(6) { bridgeOver(ScriptedVideoEngine(), classLoader = churnLoader) }
        val capacityGate = CountDownLatch(1)
        val capacityLoader = MixedLoader(capacityGate)
        val capacityEngines: MutableList<PlaybackEngine> = mutableListOf()
        try {
            runBlocking {
                val kinds: List<String> = listOf("ok", "throw", "error", "flag", "park")
                var round = 0
                while (round < 40) {
                    val jobs: MutableList<Job> = mutableListOf()
                    repeat(25) { index: Int ->
                        val engine: PlaybackEngine = churnEngines[random.nextInt(churnEngines.size)]
                        val kind: String = kinds[random.nextInt(kinds.size)]
                        val cancelEarly: Boolean = random.nextInt(3) == 0
                        val job: Job = launch(Dispatchers.Default) {
                            try {
                                engine.load(AudioSource.Asset("$kind-$round-$index.mp3"))
                            } catch (_: Throwable) {
                                // every outcome is acceptable here; this test is about the permits
                            }
                        }
                        if (cancelEarly) job.cancel()
                        jobs += job
                    }
                    // Without this the cancels could beat every launched load to the loader, and nothing would be parked.
                    if (round == 0) assertTrue(waitUntil { churnLoader.entered.get() > 0 }, "seed=$seed: no load reached the loader")
                    // abandon every parked one: cancel, the loader stays stuck until the gate opens
                    jobs.forEach { it.cancel() }
                    assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { jobs.forEach { it.join() }; true } ?: false, "seed=$seed round $round: cancel hung")
                    round++
                }
                assertTrue(churnLoader.entered.get() > 0, "control: the churn never reached the loader (seed=$seed)")
                churnGate.countDown()
                assertTrue(waitUntil { churnLoader.holding.get() == 0 }, "seed=$seed: parked lookups did not finish (${churnLoader.holding.get()})")
                // Full capacity again, on fresh engines: 4 x 16 park together.
                repeat(perProcess / perEngine) { capacityEngines += bridgeOver(ScriptedVideoEngine(), classLoader = capacityLoader) }
                val jobs: List<Job> = capacityEngines.flatMapIndexed { e: Int, engine: PlaybackEngine ->
                    List(perEngine) { i: Int -> launch(Dispatchers.Default) { engine.load(AudioSource.Asset("park-cap-$e-$i.mp3")) } }
                }
                assertTrue(
                    waitUntil { capacityLoader.holding.get() == perProcess },
                    "seed=$seed: only ${capacityLoader.holding.get()} of $perProcess lookups could park after the churn: a permit leaked",
                )
                val fifth = ScriptedVideoEngine()
                // Undispatched: the load has reached its wait before the test goes on.
                val fifthLoad: Job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    bridgeOver(fifth, classLoader = capacityLoader).load(AudioSource.Asset("park-fifth.mp3"))
                }
                val settle = CountDownLatch(1)
                settle.await(200, TimeUnit.MILLISECONDS)
                assertEquals(perProcess, capacityLoader.highest.get(), "seed=$seed: more than the process bound parked")
                assertTrue(fifthLoad.isActive, "control: the fifth engine's load ended while the family was exhausted")
                capacityGate.countDown()
                assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { (jobs + fifthLoad).forEach { it.join() }; true } ?: false, "seed=$seed: loads never finished after the gate opened")
                assertEquals(perProcess, capacityLoader.highest.get(), "seed=$seed: the fifth engine's lookup exceeded the bound")
            }
        } finally {
            churnGate.countDown()
            capacityGate.countDown()
            (churnEngines + capacityEngines).forEach { it.dispose() }
        }
    }

    /**
     * The documented exhausted-pool behaviour end to end ("loads queue until the caller cancels or the load timeout ends
     * them (a typed error, no hang, no new threads)"): with the family full, a healthy player's `prepare` ends in
     * `Error(AudioPlayerLoadTimeoutException)` and nothing stays loaded, its cancelled lookups never reach its loader,
     * `release` is prompt and forwards one dispose, and a fresh player over the same loader prepares once the family frees.
     */
    @Test
    fun `an exhausted family ends a healthy prepare in the typed timeout and a later prepare succeeds`() {
        val perEngine: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE
        val perProcess: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_PROCESS
        val stuckGate = CountDownLatch(1)
        val stuckLoader = MixedLoader(stuckGate)
        val stuckEngines: List<PlaybackEngine> = List(perProcess / perEngine) { bridgeOver(ScriptedVideoEngine(), classLoader = stuckLoader) }
        val healthyLoader = MixedLoader(CountDownLatch(1))
        val video = ScriptedVideoEngine()
        val player: AudioPlayer = createAudioPlayer(
            engine = bridgeOver(video, classLoader = healthyLoader),
            config = AudioPlayerConfig(loadTimeout = 150.milliseconds),
            coroutineContext = Dispatchers.Default,
        )
        try {
            runBlocking {
                // control: before the family is full the same prepare works
                player.prepare(AudioSource.Asset("ok-before.mp3"))
                assertIs<PlayerState.Ready>(player.stateFlow.value, "control: a healthy prepare failed on a free family")
                player.unload()
                assertEquals(1, healthyLoader.entered.get())
                val jobs: List<Job> = stuckEngines.flatMapIndexed { e: Int, engine: PlaybackEngine ->
                    List(perEngine) { i: Int -> launch(Dispatchers.Default) { engine.load(AudioSource.Asset("park-$e-$i.mp3")) } }
                }
                assertTrue(waitUntil { stuckLoader.holding.get() == perProcess }, "control: the family never filled (${stuckLoader.holding.get()})")
                repeat(12) { attempt: Int ->
                    val returned: Boolean = withTimeoutOrNull(HANG_BOUND_MS) { player.prepare(AudioSource.Asset("ok-$attempt.mp3")); true } ?: false
                    assertTrue(returned, "attempt $attempt: prepare hung on an exhausted family")
                    val state: PlayerState = player.stateFlow.value
                    assertIs<PlayerState.Error>(state, "attempt $attempt: $state")
                    assertTrue(state.cause is AudioPlayerLoadTimeoutException, "attempt $attempt: cause ${state.cause}")
                    assertTrue(!video.holdsSource, "attempt $attempt: a timed-out prepare left a source loaded")
                }
                assertEquals(1, healthyLoader.entered.get(), "a cancelled queued lookup reached the healthy loader while the family was full")
                stuckGate.countDown()
                assertTrue(waitUntil { stuckLoader.holding.get() == 0 }, "the stuck lookups did not finish")
                jobs.forEach { it.cancel() }
                player.prepare(AudioSource.Asset("ok-after.mp3"))
                assertIs<PlayerState.Ready>(player.stateFlow.value, "a prepare after the family freed did not succeed: ${player.stateFlow.value}")
                assertEquals(2, healthyLoader.entered.get(), "only the first and the last prepare may reach the loader")
                val released: Boolean = withTimeoutOrNull(HANG_BOUND_MS) { player.release(); true } ?: false
                assertTrue(released, "release hung")
                assertEquals(1, video.disposeCount.get(), "dispose was not forwarded exactly once")
            }
        } finally {
            stuckGate.countDown()
            player.release()
            stuckEngines.forEach { it.dispose() }
        }
    }

    /**
     * Only an asset lookup is pooled ("Any other asset path is resolved on a thread of Dispatchers.IO ..."): with the
     * family exhausted a `File` or `Remote` load of a healthy engine does not queue, it reaches the video engine at once.
     * (The bridge docs say "the loads of every such engine queue"; that holds for asset loads only.)
     */
    @Test
    fun `an exhausted family does not queue file and remote loads`() {
        val perEngine: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE
        val perProcess: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_PROCESS
        val gate = CountDownLatch(1)
        val loader = MixedLoader(gate)
        val stuckEngines: List<PlaybackEngine> = List(perProcess / perEngine) { bridgeOver(ScriptedVideoEngine(), classLoader = loader) }
        val video = ScriptedVideoEngine()
        val healthy: PlaybackEngine = bridgeOver(video, classLoader = loader)
        try {
            runBlocking {
                val jobs: List<Job> = stuckEngines.flatMapIndexed { e: Int, engine: PlaybackEngine ->
                    List(perEngine) { i: Int -> launch(Dispatchers.Default) { engine.load(AudioSource.Asset("park-f$e-$i.mp3")) } }
                }
                assertTrue(waitUntil { loader.holding.get() == perProcess }, "control: the family never filled (${loader.holding.get()})")
                val prompt: Boolean = withTimeoutOrNull(HANG_BOUND_MS) {
                    healthy.load(AudioSource.File("/music/a.mp3"))
                    healthy.load(AudioSource.Remote("https://example.test/b.mp3"))
                    true
                } ?: false
                assertTrue(prompt, "a file or remote load queued behind the exhausted family")
                assertEquals(2, video.loaded.size)
                assertEquals(perProcess, loader.entered.get(), "control: only the stuck lookups ever reached the loader")
                gate.countDown()
                jobs.forEach { it.cancel() }
            }
        } finally {
            gate.countDown()
            (stuckEngines + healthy).forEach { it.dispose() }
        }
    }
}
