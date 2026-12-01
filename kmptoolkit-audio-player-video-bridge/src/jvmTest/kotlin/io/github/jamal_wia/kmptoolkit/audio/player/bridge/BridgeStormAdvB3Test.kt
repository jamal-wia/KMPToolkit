package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adversarial round 3, unit B, character concurrency-storm: the abandonable asset lookup of
 * `VideoBackedPlaybackEngine` under cancel / reload / release / deadline storms.
 *
 * Sentences checked (PlaybackEngine KDoc): "`load` honors cancellation and returns promptly after it, whatever the native
 * side does. Work it abandons frees its own resources when it finishes"; "Cancelled, it leaves nothing loaded";
 * (AudioPlayer.prepare KDoc) a load is bounded by `loadTimeout` and "the engine's load is cancelled, nothing stays
 * loaded"; (AudioPlayer.release KDoc) "neither release, unload, a newer prepare nor the load timeout waits for it".
 */
class BridgeStormAdvB3Test {

    /**
     * A loader that parks in `getResource` until the gate of that path opens, optionally ignoring interrupts, and counts
     * every entry and every exit.
     */
    private class GateLoader : ClassLoader(null) {
        val gates: ConcurrentHashMap<String, CountDownLatch> = ConcurrentHashMap()
        val ignoresInterrupt: ConcurrentHashMap<String, Boolean> = ConcurrentHashMap()
        val entered: ConcurrentHashMap<String, CountDownLatch> = ConcurrentHashMap()
        val asked: AtomicInteger = AtomicInteger()
        val exited: AtomicInteger = AtomicInteger()
        val parkedNow: AtomicInteger = AtomicInteger()

        fun gate(path: String): CountDownLatch = gates.computeIfAbsent(path) { CountDownLatch(1) }
        fun enteredLatch(path: String): CountDownLatch = entered.computeIfAbsent(path) { CountDownLatch(1) }

        override fun getResource(name: String): URL? {
            asked.incrementAndGet()
            parkedNow.incrementAndGet()
            enteredLatch(name).countDown()
            try {
                var tries = 0
                while (tries++ < 3) {
                    try {
                        if (gate(name).await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) break
                    } catch (e: InterruptedException) {
                        if (ignoresInterrupt[name] != true) throw e
                    }
                }
            } finally {
                parkedNow.decrementAndGet()
                exited.incrementAndGet()
            }
            return null
        }
    }

    private fun ioLimit(): Int =
        System.getProperty("kotlinx.coroutines.io.parallelism")?.toIntOrNull()
            ?: maxOf(64, Runtime.getRuntime().availableProcessors())

    /** Occupies every Dispatchers.IO thread at once; fails when a parked lookup still holds one. */
    private fun assertIoPoolIsFree(limit: Int, why: String) {
        val arrived = CountDownLatch(limit)
        val go = CountDownLatch(1)
        runBlocking {
            val jobs: List<Job> = List(limit) {
                launch(Dispatchers.IO) {
                    arrived.countDown()
                    go.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
                }
            }
            val all: Boolean = arrived.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
            go.countDown()
            jobs.forEach { it.join() }
            assertTrue(all, "Dispatchers.IO lost a thread: $why")
        }
    }

    /**
     * Seeded storm of 1000 cancel / reload cycles over a loader that parks, with every resource counted: each lookup
     * that was entered ends (control), the pool threads are all free afterwards, the video engine saw exactly the loads
     * that completed (in order) and never an abandoned path.
     */
    @Test
    fun `a thousand cancel and reload cycles leave every lookup finished and only completed loads reached the engine`() {
        val seed = 20_261_127L
        val rng = Random(seed)
        val loader = GateLoader()
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video, classLoader = loader)
        val expected: MutableList<String> = mutableListOf()
        val pendingGates: MutableList<CountDownLatch> = mutableListOf()
        try {
            runBlocking {
                repeat(CYCLES) { cycle: Int ->
                    val path = "c$cycle.mp3"
                    val stubborn: Boolean = rng.nextInt(10) < 3
                    loader.ignoresInterrupt[path] = stubborn
                    val outcome: Int = rng.nextInt(3) // 0 cancel, 1 complete, 2 cancel then reload the same path
                    val job: Job = launch(Dispatchers.Default) { engine.load(AudioSource.Asset(path)) }
                    assertTrue(
                        loader.enteredLatch(path).await(HANG_BOUND_MS, TimeUnit.MILLISECONDS),
                        "seed $seed cycle $cycle: lookup never entered the loader",
                    )
                    if (outcome == 1) {
                        loader.gate(path).countDown()
                        assertTrue(
                            withTimeoutOrNull(HANG_BOUND_MS) { job.join(); true } ?: false,
                            "seed $seed cycle $cycle: completed load did not return",
                        )
                        expected += path
                    } else {
                        job.cancel()
                        assertTrue(
                            withTimeoutOrNull(HANG_BOUND_MS) { job.join(); true } ?: false,
                            "seed $seed cycle $cycle: cancel did not return (stubborn=$stubborn)",
                        )
                        if (stubborn) pendingGates += loader.gate(path) else Unit
                        if (outcome == 2) {
                            val again = "again$cycle.mp3"
                            val reload: Job = launch(Dispatchers.Default) { engine.load(AudioSource.Asset(again)) }
                            assertTrue(loader.enteredLatch(again).await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "reload not entered")
                            loader.gate(again).countDown()
                            assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { reload.join(); true } ?: false, "reload hung")
                            expected += again
                        }
                    }
                    // a bounded number of stubborn lookups stays parked: open the oldest ones late, after newer cycles ran
                    if (pendingGates.size > 12) pendingGates.removeAt(0).countDown()
                }
            }
        } finally {
            loader.gates.values.forEach { it.countDown() }
        }
        val settle = CountDownLatch(1)
        var waited = 0L
        while (loader.exited.get() < loader.asked.get() && waited < HANG_BOUND_MS) {
            settle.await(20, TimeUnit.MILLISECONDS)
            waited += 20
        }
        assertEquals(loader.asked.get(), loader.exited.get(), "seed $seed: a lookup never finished (leaked thread)")
        assertTrue(loader.asked.get() >= CYCLES, "control: every cycle asked the loader")
        assertEquals(0, loader.parkedNow.get(), "seed $seed: parked lookups remain")
        val seen: List<String> = video.loaded.map { (it as VideoSource.Asset).path }
        assertEquals(expected, seen, "seed $seed: the engine saw loads that were abandoned or lost some that completed")
        engine.dispose()
        assertIoPoolIsFree(ioLimit(), "after $CYCLES cancel/reload cycles (seed $seed)")
        // no cancel left an interrupt flag on a pool thread
        val dirty = AtomicInteger()
        val probed = AtomicInteger()
        runBlocking {
            List(256) { launch(Dispatchers.IO) { probed.incrementAndGet(); if (Thread.currentThread().isInterrupted) dirty.incrementAndGet() } }.forEach { it.join() }
        }
        assertEquals(256, probed.get(), "control: every probe ran")
        assertEquals(0, dirty.get(), "seed $seed: a pool thread kept its interrupt flag")
    }

    /**
     * A lookup that fails on a live caller (the loader throws) is that load's failure only: the engine's own lookup scope
     * survives it, so the next load, and a load after a cancelled one, still work (the engine owns the scope for its whole
     * life: PlaybackEngine KDoc "tolerate the wrong state", a failed load leaves the engine usable).
     */
    @Test
    fun `a lookup that failed leaves the engine able to load the next asset`() {
        val loader = object : ClassLoader(null) {
            override fun getResource(name: String): URL? {
                if (name.startsWith("bad")) throw IllegalStateException("loader failure for $name")
                return null
            }
        }
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video, classLoader = loader)
        runBlocking {
            repeat(5) { round: Int ->
                val failure: Throwable? = runCatching { engine.load(AudioSource.Asset("bad$round.mp3")) }.exceptionOrNull()
                assertTrue(failure is Mapped && failure.original is IllegalStateException, "round $round: failure $failure")
                engine.load(AudioSource.Asset("good$round.mp3"))
            }
        }
        assertEquals(List(5) { index: Int -> VideoSource.Asset("good$index.mp3") as VideoSource }, video.loaded.toList())
        engine.dispose()
    }

    /**
     * Late failures of abandoned lookups: a RuntimeException and an Error thrown by the loader after the caller left
     * reach no thread's uncaught handler, and the next load on the same engine works.
     */
    @Test
    fun `an abandoned lookup that throws late reaches no uncaught handler and the next load works`() {
        val previous: Thread.UncaughtExceptionHandler? = Thread.getDefaultUncaughtExceptionHandler()
        val uncaught: MutableList<Throwable> = CopyOnWriteArrayList()
        Thread.setDefaultUncaughtExceptionHandler { _, error: Throwable -> uncaught += error }
        val gate = CountDownLatch(1)
        val exited = CountDownLatch(2)
        val entered = CountDownLatch(2)
        val loader = object : ClassLoader(null) {
            override fun getResource(name: String): URL? {
                if (!name.startsWith("late")) return null
                entered.countDown()
                var tries = 0
                while (tries++ < 3) {
                    try {
                        if (gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) break
                    } catch (_: InterruptedException) {
                        // ignores interrupts
                    }
                }
                exited.countDown()
                if (name.startsWith("lateError")) throw StackOverflowError("late error")
                throw IllegalStateException("late failure")
            }
        }
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video, classLoader = loader)
        try {
            runBlocking {
                val jobs: List<Job> = listOf("lateFailure.mp3", "lateError.mp3").map { path: String ->
                    launch(Dispatchers.Default) { engine.load(AudioSource.Asset(path)) }
                }
                assertTrue(entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "lookups not entered")
                jobs.forEach { it.cancel() }
                assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { jobs.forEach { it.join() }; true } ?: false, "cancel hung")
                gate.countDown()
                assertTrue(exited.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "control: abandoned lookups did not finish")
                engine.load(AudioSource.Asset("fine.mp3"))
            }
        } finally {
            gate.countDown()
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        assertEquals(listOf<VideoSource>(VideoSource.Asset("fine.mp3")), video.loaded.toList())
        assertEquals(emptyList(), uncaught, "an abandoned lookup's failure reached an uncaught handler")
        engine.dispose()
    }

    /**
     * A loader that itself throws a CancellationException while the player still wants the load is a failure like any
     * other (PlaybackEngine KDoc: "A CancellationException thrown while the calling coroutine is still active ... is a
     * failure like any other"): the player ends in Error and prepare returns.
     */
    @Test
    fun `a loader throwing cancellation on its own ends the prepare in error`() {
        val loader = object : ClassLoader(null) {
            override fun getResource(name: String): URL? = throw CancellationException("loader gave up")
        }
        val video = ScriptedVideoEngine()
        val player: AudioPlayer = createAudioPlayer(
            engine = bridgeOver(video, classLoader = loader),
            config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
            coroutineContext = Dispatchers.Default,
        )
        try {
            runBlocking {
                val returned: Boolean = withTimeoutOrNull(HANG_BOUND_MS) { player.prepare(AudioSource.Asset("x.mp3")); true } ?: false
                assertTrue(returned, "prepare never returned")
            }
            val state: PlayerState = player.stateFlow.value
            assertTrue(state is PlayerState.Error, "state after a self-cancelling loader: $state")
            assertEquals(emptyList(), video.loaded.toList())
        } finally {
            player.release()
        }
    }

    /**
     * Seeded interleavings of prepare, unload, release and newer prepares over a parked lookup, through the real
     * player: every call returns, the engine is disposed exactly once after the last release, nothing is called after
     * dispose, and no load reaches the engine after the player was released.
     */
    @Test
    fun `seeded prepare unload release interleavings over parked lookups dispose once and load nothing after release`() {
        val seed = 7_127L
        val rng = Random(seed)
        var parkedAtRelease = 0
        repeat(PLAYER_ROUNDS) { round: Int ->
            val loader = GateLoader()
            val video = ScriptedVideoEngine()
            val player: AudioPlayer = createAudioPlayer(
                engine = bridgeOver(video, classLoader = loader),
                config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
                coroutineContext = Dispatchers.Default,
            )
            val tag = "seed $seed round $round"
            try {
                runBlocking {
                    val prepares: MutableList<Job> = mutableListOf()
                    val steps: Int = 2 + rng.nextInt(4)
                    repeat(steps) { step: Int ->
                        val path = "r$round-$step.mp3"
                        loader.ignoresInterrupt[path] = rng.nextBoolean()
                        when (rng.nextInt(4)) {
                            0, 1 -> {
                                prepares += launch(Dispatchers.Default) { player.prepare(AudioSource.Asset(path)) }
                                // soft wait: a prepare launched concurrently with an earlier one may be superseded before its lookup starts
                                if (rng.nextBoolean()) loader.enteredLatch(path).await(SOFT_ENTER_MS, TimeUnit.MILLISECONDS)
                            }
                            2 -> {
                                val unloaded: Boolean = withTimeoutOrNull(PROMPT_MS) { player.unload(); true } ?: false
                                assertTrue(unloaded, "$tag: unload waited for a parked lookup")
                            }
                            else -> loader.gates.values.forEach { it.countDown() }
                        }
                    }
                    parkedAtRelease += loader.parkedNow.get()
                    val released: Boolean = withTimeoutOrNull(PROMPT_MS) { player.release(); true } ?: false
                    assertTrue(released, "$tag: release waited for a parked lookup")
                    loader.gates.values.forEach { it.countDown() }
                    val joined: Boolean = withTimeoutOrNull(HANG_BOUND_MS) { prepares.forEach { it.join() }; true } ?: false
                    assertTrue(joined, "$tag: a prepare never returned after release")
                    val settle = CountDownLatch(1)
                    var waited = 0L
                    while (video.disposeCount.get() == 0 && waited < HANG_BOUND_MS) {
                        settle.await(20, TimeUnit.MILLISECONDS)
                        waited += 20
                    }
                    assertEquals(1, video.disposeCount.get(), "$tag: dispose count")
                    assertEquals("dispose", video.calls.last(), "$tag: a call came after dispose: ${video.calls}")
                    val disposeAt: Int = video.calls.indexOf("dispose")
                    assertTrue(disposeAt == video.calls.lastIndex, "$tag: ${video.calls}")
                    val loadedAtDispose: Int = video.loaded.size
                    // a prepare that started after the release reports the released error (AudioPlayer KDoc 3), not a load
                    val finalState: PlayerState = player.stateFlow.value
                    assertTrue(
                        finalState == PlayerState.Idle ||
                            (finalState is PlayerState.Error && finalState.cause is AudioPlayerReleasedException),
                        "$tag: state $finalState",
                    )
                    loader.gates.values.forEach { it.countDown() }
                    val quiet = CountDownLatch(1)
                    quiet.await(50, TimeUnit.MILLISECONDS)
                    assertEquals(loadedAtDispose, video.loaded.size, "$tag: a load reached the engine after it was disposed")
                }
            } finally {
                loader.gates.values.forEach { it.countDown() }
            }
            // control: every lookup that was entered ended
            val settle = CountDownLatch(1)
            var waited = 0L
            while (loader.exited.get() < loader.asked.get() && waited < HANG_BOUND_MS) {
                settle.await(20, TimeUnit.MILLISECONDS)
                waited += 20
            }
            assertEquals(loader.asked.get(), loader.exited.get(), "$tag: a lookup never finished")
        }
        assertTrue(parkedAtRelease > 0, "control: some release must have met a parked lookup (seed $seed)")
    }

    /**
     * The load deadline racing the lookup's return at the same instant (seeded delays straddling a 15 ms timeout),
     * through the real player: prepare returns, the state is Ready or the timeout error, and a timeout never leaves
     * a source loaded in the video engine; Ready always has exactly one load.
     */
    @Test
    fun `the load timeout racing the lookup return never leaves a source loaded after the error`() {
        val seed = 15_015L
        val rng = Random(seed)
        var ready = 0
        var timedOut = 0
        repeat(DEADLINE_ROUNDS) { round: Int ->
            val delayMs: Long = 5L + rng.nextLong(0L, 21L)
            val never = CountDownLatch(1)
            val loader = object : ClassLoader(null) {
                override fun getResource(name: String): URL? {
                    try {
                        never.await(delayMs, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        throw InterruptedException("interrupted by the deadline")
                    }
                    return null
                }
            }
            val video = ScriptedVideoEngine()
            val player: AudioPlayer = createAudioPlayer(
                engine = bridgeOver(video, classLoader = loader),
                config = AudioPlayerConfig(loadTimeout = 15.milliseconds),
                coroutineContext = Dispatchers.Default,
            )
            val tag = "seed $seed round $round delay $delayMs"
            try {
                runBlocking {
                    val returned: Boolean = withTimeoutOrNull(HANG_BOUND_MS) { player.prepare(AudioSource.Asset("d.mp3")); true } ?: false
                    assertTrue(returned, "$tag: prepare never returned")
                }
                when (val state: PlayerState = player.stateFlow.value) {
                    is PlayerState.Ready -> {
                        ready++
                        assertEquals(1, video.loaded.size, "$tag: Ready without exactly one load")
                        assertTrue(video.holdsSource, "$tag: Ready but the engine holds no source")
                    }
                    is PlayerState.Error -> {
                        timedOut++
                        assertTrue(state.cause is AudioPlayerLoadTimeoutException, "$tag: error ${state.cause}")
                        assertTrue(!video.holdsSource, "$tag: timeout error with a source still loaded; calls ${video.calls}")
                    }
                    else -> throw AssertionError("$tag: state $state")
                }
            } finally {
                player.release()
            }
        }
        assertTrue(ready > 0 && timedOut > 0, "control: both outcomes must occur (ready=$ready timedOut=$timedOut seed $seed)")
    }

    private companion object {
        const val CYCLES: Int = 1_000
        const val PLAYER_ROUNDS: Int = 120
        const val DEADLINE_ROUNDS: Int = 150
        const val PROMPT_MS: Long = 3_000L
        const val SOFT_ENTER_MS: Long = 100L
    }
}
