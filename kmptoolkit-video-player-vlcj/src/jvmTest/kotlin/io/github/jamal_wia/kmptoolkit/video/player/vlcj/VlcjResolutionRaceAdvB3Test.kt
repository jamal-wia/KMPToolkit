package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adversarial round 3, unit B, concurrency-storm, against the abandonable source resolution of `VlcjVideoEngine.load`
 * (the engine-owned scope and the one-owner handoff of round 2).
 *
 * Sentences checked: the video contract "Honors cancellation - when the calling coroutine is cancelled ...
 * CancellationException propagates", the temporary asset copy "deleted when the media is unloaded" (ResolvedMedia KDoc:
 * "a file extracted for this media alone"), whichever side lets go of it, and the engine's `release()`/`dispose()`
 * promise that an abandoned resolution does not keep a dropped engine reachable (VlcjVideoEngineCleanerTest).
 */
@OptIn(ToolkitInternalApi::class)
class VlcjResolutionRaceAdvB3Test {

    private val inline: Executor = Executor { it.run() }

    private fun engineWith(resolve: (VideoSource, ClassLoader) -> ResolvedMedia): VlcjVideoEngine =
        VlcjVideoEngine(
            vlcArgs = emptyList(),
            discover = { false },
            createRuntime = { FakeVlcRuntime() },
            teardown = inline,
            resolve = resolve,
        )

    private fun copyMedia(): ResolvedMedia {
        val file = AssetCopies.create(".mp3")
        return ResolvedMedia(file.absolutePath, emptyList(), isLocal = true, temporaryFile = file)
    }

    private fun spin(count: Int) {
        repeat(count) { Thread.onSpinWait() }
    }

    /**
     * The resolution returning its media and the caller's cancellation landing at the same instant (a barrier both sides
     * cross, seeded spins to shift one against the other), 600 times: whichever side wins, the temporary copy is
     * deleted exactly when its owner lets go, so no copy outlives the engines (control: both outcomes occur, and a copy
     * was made in every iteration).
     */
    @Test
    fun `a resolution returning at the instant of the cancel never leaks its copy`() {
        val seed = 3_130L
        val rng = Random(seed)
        val baseline: Int = AssetCopies.liveCount
        val made = AtomicInteger()
        var cancelled = 0
        var resolved = 0
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            repeat(RACES) { round: Int ->
                val barrier = CyclicBarrier(2)
                val resolveSpin: Int = rng.nextInt(3_000)
                val cancelSpin: Int = rng.nextInt(3_000)
                val engine: VlcjVideoEngine = engineWith { _, _ ->
                    barrier.await(BOUND_MS, TimeUnit.MILLISECONDS)
                    spin(resolveSpin)
                    val media: ResolvedMedia = copyMedia()
                    made.incrementAndGet() // counts a registered copy: see the settle loop below
                    media
                }
                val load: Deferred<Unit> = scope.async { engine.load(VideoSource.File("ignored-$round")) }
                try {
                    barrier.await(BOUND_MS, TimeUnit.MILLISECONDS)
                } catch (e: java.util.concurrent.TimeoutException) {
                    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                    val state: String = if (load.isCompleted) "completed: ${load.getCompletionExceptionOrNull()}" else "still running"
                    throw AssertionError("seed $seed round $round: the resolution never started; load $state")
                }
                spin(cancelSpin)
                load.cancel()
                val outcome: Result<Unit>? = runBlocking { withTimeoutOrNull(BOUND_MS) { runCatching { load.await() } } }
                assertTrue(outcome != null, "seed $seed round $round: load did not return after the cancel")
                val failure: Throwable? = outcome.exceptionOrNull()
                if (failure is CancellationException) cancelled++ else resolved++
                assertTrue(
                    failure is CancellationException || failure is VlcUnavailableException,
                    "seed $seed round $round: unexpected outcome $failure",
                )
                engine.dispose()
            }
        } finally {
            scope.cancel()
        }
        var tries = 0
        val settle = CountDownLatch(1)
        // Advisor ruling round 3 (D-24): settle only once every copy has been registered (made == RACES); before that the
        // last abandoned resolution may not have created its copy yet and liveCount == baseline would be premature.
        while ((made.get() < RACES || AssetCopies.liveCount > baseline) && tries++ < SETTLE_TRIES) settle.await(10, TimeUnit.MILLISECONDS)
        assertEquals(RACES, made.get(), "control: every iteration produced a copy")
        assertEquals(baseline, AssetCopies.liveCount, "seed $seed: copies leaked (cancelled=$cancelled resolved=$resolved)")
        assertTrue(cancelled > 0, "control: the cancel must win sometimes (seed $seed)")
    }

    /**
     * An abandoned, still-stuck resolution does not keep a dropped engine reachable (the resolution captures locals
     * only): the engine is collected while the resolution is parked. Control: the same engine held by a strong
     * reference is not collected.
     */
    @Test
    fun `an engine dropped while an abandoned resolution is stuck is collected`() {
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val reference: WeakReference<VlcjVideoEngine> = startAndAbandon(gate, entered)
        try {
            assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS), "the resolution never started")
            var cleared = false
            var tries = 0
            val settle = CountDownLatch(1)
            while (!cleared && tries++ < SETTLE_TRIES) {
                System.gc()
                settle.await(10, TimeUnit.MILLISECONDS)
                cleared = reference.get() == null
            }
            assertTrue(cleared, "a stuck abandoned resolution kept the dropped engine reachable")
        } finally {
            gate.countDown()
        }
        val held: VlcjVideoEngine = engineWith { _, _ -> copyMedia() }
        val control: WeakReference<VlcjVideoEngine> = WeakReference(held)
        System.gc()
        assertTrue(control.get() != null, "control: a held engine must not be collected")
        held.dispose()
    }

    /**
     * 500 seeded cancel / reload cycles whose resolution makes a temporary copy and then parks (a third ignoring
     * interrupts), with the engine disposed while abandoned resolutions are still parked: every copy is deleted when its
     * resolution finishes, whichever side lets go ("the temporary asset copy [is] deleted"), every resolution that was
     * entered ends (control), and no load returns normally.
     */
    @Test
    fun `five hundred cancel and reload cycles with a copy each leave no copy and no parked resolution`() {
        val seed = 5_005L
        val rng = Random(seed)
        val baseline: Int = AssetCopies.liveCount
        val entered = AtomicInteger()
        val exited = AtomicInteger()
        val gates: MutableList<CountDownLatch> = java.util.Collections.synchronizedList(mutableListOf())
        val engines: MutableList<VlcjVideoEngine> = mutableListOf()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            repeat(STORM_CYCLES) { cycle: Int ->
                val gate = CountDownLatch(1)
                val arrived = CountDownLatch(1)
                val stubborn: Boolean = rng.nextInt(3) == 0
                gates += gate
                val engine: VlcjVideoEngine = engineWith { _, _ ->
                    entered.incrementAndGet()
                    val media: ResolvedMedia = copyMedia()
                    arrived.countDown()
                    var tries = 0
                    while (tries++ < 3) {
                        try {
                            if (gate.await(BOUND_MS, TimeUnit.MILLISECONDS)) break
                        } catch (e: InterruptedException) {
                            if (!stubborn) {
                                exited.incrementAndGet()
                                media.discard()
                                throw e
                            }
                        }
                    }
                    exited.incrementAndGet()
                    media
                }
                engines += engine
                val load: Deferred<Unit> = scope.async { engine.load(VideoSource.File("storm-$cycle")) }
                assertTrue(arrived.await(BOUND_MS, TimeUnit.MILLISECONDS), "seed $seed cycle $cycle: resolution never started")
                load.cancel()
                val ended: Boolean = runBlocking { withTimeoutOrNull(BOUND_MS) { runCatching { load.await() }; true } } ?: false
                assertTrue(ended, "seed $seed cycle $cycle: cancelled load did not return (stubborn=$stubborn)")
                // dispose some engines while their abandoned resolution is still parked, open some gates late
                if (rng.nextInt(3) == 0) engine.dispose()
                if (gates.size > 10) gates.removeAt(0).countDown()
            }
        } finally {
            gates.forEach { it.countDown() }
            scope.cancel()
        }
        var tries = 0
        val settle = CountDownLatch(1)
        while ((exited.get() < entered.get() || AssetCopies.liveCount > baseline) && tries++ < SETTLE_TRIES) {
            settle.await(10, TimeUnit.MILLISECONDS)
        }
        engines.forEach { it.dispose() }
        tries = 0
        while (AssetCopies.liveCount > baseline && tries++ < SETTLE_TRIES) settle.await(10, TimeUnit.MILLISECONDS)
        assertEquals(STORM_CYCLES, entered.get(), "control: every cycle entered its resolution (seed $seed)")
        assertEquals(entered.get(), exited.get(), "seed $seed: a resolution never finished")
        assertEquals(baseline, AssetCopies.liveCount, "seed $seed: temporary copies leaked")
    }

    private fun startAndAbandon(gate: CountDownLatch, entered: CountDownLatch): WeakReference<VlcjVideoEngine> {
        val engine: VlcjVideoEngine = engineWith { _, _ ->
            entered.countDown()
            var tries = 0
            while (tries++ < 3) {
                try {
                    if (gate.await(BOUND_MS, TimeUnit.MILLISECONDS)) break
                } catch (_: InterruptedException) {
                    // ignores interrupts
                }
            }
            copyMedia()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val load: Deferred<Unit> = scope.async { engine.load(VideoSource.File("abandoned")) }
        assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS), "the resolution never started")
        load.cancel()
        runBlocking { withTimeoutOrNull(BOUND_MS) { runCatching { load.await() } } }
        scope.cancel()
        return WeakReference(engine)
    }

    private companion object {
        const val RACES: Int = 600
        const val STORM_CYCLES: Int = 500
        const val BOUND_MS: Long = 10_000L
        const val SETTLE_TRIES: Int = 1_000
    }
}
