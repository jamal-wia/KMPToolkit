package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatus
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.Foundation.NSThread
import platform.Foundation.NSURL

/**
 * Unit I, round 1, fixer's adjacent checks. `PlaybackEngine`: "Cancelled, it leaves nothing loaded". A load cancelled after its
 * main-thread body finished is torn down exactly once (control counter), stays quiet toward the listener, and the engine loads
 * again afterwards; the cells that hold hooks replace an equal-but-distinct hook (decision D-9).
 */
@OptIn(ToolkitInternalApi::class, DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class, ExperimentalForeignApi::class)
class AvPlayerEngineCancelledLoadFixAdvI1Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    @Test
    fun aLoadCancelledAfterItsBodyFinishedIsTornDownOnceAndTheEngineLoadsAgain() {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val heard = AtomicInt(0)
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() {
                heard.addAndGet(1)
            }

            override fun onFailed(cause: Throwable) {
                heard.addAndGet(1)
            }

            override fun onBufferingChanged(isBuffering: Boolean) {
                heard.addAndGet(1)
            }
        })
        val caller = newSingleThreadContext("adv-i1-fix-caller")
        val scope = CoroutineScope(SupervisorJob() + caller)
        val gate = AtomicInt(0)
        val blockerRunning = AtomicInt(0)
        try {
            val loading: Job = scope.launch { engine.load(AudioSource.File(movie.path)) }
            val blocker: Job = scope.launch {
                blockerRunning.value = 1
                var waits = 0
                while (gate.value == 0) {
                    check(waits++ < BLOCK_WAITS) { "Timed out: the gate" }
                    NSThread.sleepForTimeInterval(BLOCK_WAIT_SECONDS)
                }
            }
            pumpMainUntil("the blocker to hold the caller thread") { blockerRunning.value == 1 }
            pumpMainUntil("the load's main-thread body to finish") { engine.durationMs() > 0L }
            loading.cancel()
            gate.value = 1
            pumpMainUntil("the cancelled load to settle") { loading.isCompleted && blocker.isCompleted }
            pumpMainUntil("the teardown to run on main") { tearDowns.value >= 1 }

            assertFalse(engine.hasPlayer, "a cancelled load left its session loaded")
            assertEquals(0, engine.durationMs(), "the getters must answer the empty state")
            engine.release()
            pumpMainSlices(slices = 3) { }
            assertEquals(1, tearDowns.value, "the cancelled session must be torn down exactly once")
            assertEquals(0, heard.value, "a cancelled load must not reach the listener")

            // Control: the same engine loads again, so the counter above can tell a second teardown from none.
            // The cleanup below may release while this load's caller has not resumed yet; `load` then throws (it never
            // returns normally for a source release() freed), which is expected and must not escape the launch.
            scope.launch { runCatching { engine.load(AudioSource.File(movie.path)) } }
            pumpMainUntil("the second load") { engine.hasPlayer && engine.durationMs() > 0L }
            assertTrue(engine.hasPlayer, "control: the engine must load after a cancelled load")
        } finally {
            gate.value = 1
            engine.release()
            scope.cancel()
            caller.close()
            pumpMainSlices(slices = 3) { }
        }
    }

    @Test
    fun aValueEqualStatusHookInstalledSecondReplacesTheFirst() {
        val engine: AvPlayerEngine = newEngine()
        val firstRan = AtomicInt(0)
        val secondRan = AtomicInt(0)
        engine.itemStatusOf = EqualStatusHook(firstRan)
        engine.itemStatusOf = EqualStatusHook(secondRan)
        engine.itemStatusOf(AVPlayerItem(uRL = NSURL.fileURLWithPath(movie.path)))
        assertEquals(0, firstRan.value, "the replaced status hook ran")
        assertEquals(1, secondRan.value, "control: the installed status hook must run")
    }

    @Test
    fun aValueEqualStallHookInstalledSecondReplacesTheFirst() {
        val engine: AvPlayerEngine = newEngine()
        val firstRan = AtomicInt(0)
        val secondRan = AtomicInt(0)
        engine.stalledOf = EqualStallHook(firstRan)
        engine.stalledOf = EqualStallHook(secondRan)
        engine.stalledOf(platform.AVFoundation.AVPlayer())
        assertEquals(0, firstRan.value, "the replaced stall hook ran")
        assertEquals(1, secondRan.value, "control: the installed stall hook must run")
    }

    private class EqualStatusHook(private val ran: AtomicInt) : (AVPlayerItem) -> AVPlayerItemStatus {
        override fun invoke(item: AVPlayerItem): AVPlayerItemStatus {
            ran.addAndGet(1)
            return AVPlayerItemStatusReadyToPlay
        }

        override fun equals(other: Any?): Boolean = other is EqualStatusHook
        override fun hashCode(): Int = 1
    }

    private class EqualStallHook(private val ran: AtomicInt) : (platform.AVFoundation.AVPlayer) -> Boolean {
        override fun invoke(player: platform.AVFoundation.AVPlayer): Boolean {
            ran.addAndGet(1)
            return false
        }

        override fun equals(other: Any?): Boolean = other is EqualStallHook
        override fun hashCode(): Int = 1
    }

    private companion object {
        const val BLOCK_WAITS: Int = 5_000
        const val BLOCK_WAIT_SECONDS: Double = 0.002
    }
}
