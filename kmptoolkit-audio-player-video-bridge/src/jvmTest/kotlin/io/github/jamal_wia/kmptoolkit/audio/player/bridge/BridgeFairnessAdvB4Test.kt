package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Round 4, unit B, resource-starvation: fairness of the exhausted family. Documented: "loads of every such engine queue
 * until the caller cancels or the load timeout ends them" (bridge 01-overview.md). Consequence checked: when one stuck
 * lookup returns, a healthy engine that queued earlier gets the freed thread even though the engine that owned it
 * still has a long backlog of cancelled lookups (a retry loop), instead of the backlog keeping the permit.
 */
class BridgeFairnessAdvB4Test {

    /** `park*` names block until their own gate opens (ignoring interrupts); anything else returns at once. */
    private class GatedLoader : ClassLoader(null) {
        val gates: ConcurrentHashMap<String, CountDownLatch> = ConcurrentHashMap()
        val holding: AtomicInteger = AtomicInteger()
        val healthyEntered: AtomicInteger = AtomicInteger()

        fun gate(name: String): CountDownLatch = gates.computeIfAbsent(name) { CountDownLatch(1) }

        override fun getResource(name: String): URL? {
            if (name.startsWith("park")) {
                holding.incrementAndGet()
                var tries = 0
                while (tries++ < 3) {
                    try {
                        if (gate(name).await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) break
                    } catch (_: InterruptedException) {
                        // a blocking call does not see the interrupt
                    }
                }
                holding.decrementAndGet()
            } else {
                healthyEntered.incrementAndGet()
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

    @Test
    fun `one freed thread of an exhausted family goes to the engine that waited not to the backlog of the engine that held it`() {
        val perEngine: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE
        val perProcess: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_PROCESS
        val loader = GatedLoader()
        val stuckEngines: List<PlaybackEngine> = List(perProcess / perEngine) { bridgeOver(ScriptedVideoEngine(), classLoader = loader) }
        val healthyVideo = ScriptedVideoEngine()
        val healthy: PlaybackEngine = bridgeOver(healthyVideo, classLoader = loader)
        try {
            runBlocking {
                val running: List<Job> = stuckEngines.flatMapIndexed { e: Int, engine: PlaybackEngine ->
                    List(perEngine) { i: Int -> launch(Dispatchers.Default) { engine.load(AudioSource.Asset("park-$e-$i.mp3")) } }
                }
                assertTrue(waitUntil { loader.holding.get() == perProcess }, "control: the family never filled (${loader.holding.get()})")
                // The backlog of the engine whose thread will free: forty cancelled retries.
                // Undispatched: each load has reached its wait before the test goes on.
                val backlog: List<Job> = List(40) { i: Int ->
                    launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { stuckEngines[0].load(AudioSource.Asset("park-retry-$i.mp3")) }
                }
                val settle = CountDownLatch(1)
                settle.await(100, TimeUnit.MILLISECONDS)
                val waiting: Job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    healthy.load(AudioSource.Asset("healthy.mp3"))
                }
                settle.await(100, TimeUnit.MILLISECONDS)
                backlog.forEach { it.cancel() }
                assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { backlog.forEach { it.join() }; true } ?: false, "cancel hung")
                assertTrue(waiting.isActive, "control: the healthy load ended while the family was exhausted")
                assertEquals(0, loader.healthyEntered.get(), "control: the healthy lookup ran while the family was exhausted")
                // Exactly one stuck lookup of engine 0 returns.
                loader.gate("park-0-0.mp3").countDown()
                val served: Boolean = withTimeoutOrNull(HANG_BOUND_MS) { waiting.join(); true } ?: false
                assertTrue(served, "the freed thread did not reach the engine that waited (the backlog of the engine that held it kept it)")
                assertEquals(1, healthyVideo.loaded.size)
                loader.gates.values.forEach { it.countDown() }
                running.forEach { it.cancel() }
            }
        } finally {
            loader.gates.values.forEach { it.countDown() }
            (stuckEngines + healthy).forEach { it.dispose() }
        }
    }

    /**
     * Release with a lookup still queued behind an exhausted family: the player's `release` and its `prepare` return
     * promptly (nothing waits for a thread that is not coming), the cancelled queued lookup never reaches the loader even
     * after the family frees, and the video engine is disposed once.
     */
    @Test
    fun `a player released while its lookup waits for the exhausted family returns at once and never looks up`() {
        val perEngine: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE
        val perProcess: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_PROCESS
        val loader = GatedLoader()
        val stuckEngines: List<PlaybackEngine> = List(perProcess / perEngine) { bridgeOver(ScriptedVideoEngine(), classLoader = loader) }
        val video = ScriptedVideoEngine()
        val player: AudioPlayer = createAudioPlayer(
            engine = bridgeOver(video, classLoader = loader),
            config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
            coroutineContext = Dispatchers.Default,
        )
        try {
            runBlocking {
                val running: List<Job> = stuckEngines.flatMapIndexed { e: Int, engine: PlaybackEngine ->
                    List(perEngine) { i: Int -> launch(Dispatchers.Default) { engine.load(AudioSource.Asset("park-$e-$i.mp3")) } }
                }
                assertTrue(waitUntil { loader.holding.get() == perProcess }, "control: the family never filled (${loader.holding.get()})")
                val prepare: Job = launch(Dispatchers.Default) { player.prepare(AudioSource.Asset("healthy.mp3")) }
                val settle = CountDownLatch(1)
                settle.await(150, TimeUnit.MILLISECONDS)
                assertTrue(prepare.isActive, "control: prepare ended while the family was exhausted")
                val released: Boolean = withTimeoutOrNull(HANG_BOUND_MS) { player.release(); true } ?: false
                assertTrue(released, "release waited for a lookup that cannot run")
                assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { prepare.join(); true } ?: false, "prepare did not return after release")
                loader.gates.values.forEach { it.countDown() }
                assertTrue(waitUntil { loader.holding.get() == 0 }, "the stuck lookups did not finish")
                running.forEach { it.cancel() }
                // control: the family works again for a fresh engine; the released player's lookup must not have run first
                val fresh = ScriptedVideoEngine()
                bridgeOver(fresh, classLoader = loader).load(AudioSource.Asset("fresh.mp3"))
                assertEquals(1, loader.healthyEntered.get(), "the released player's cancelled lookup reached the loader")
                assertEquals(1, video.disposeCount.get(), "dispose was not forwarded exactly once")
            }
        } finally {
            loader.gates.values.forEach { it.countDown() }
            player.release()
            stuckEngines.forEach { it.dispose() }
        }
    }
}
