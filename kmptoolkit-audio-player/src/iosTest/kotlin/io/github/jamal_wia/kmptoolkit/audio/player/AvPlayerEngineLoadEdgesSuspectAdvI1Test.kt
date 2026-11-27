// Suspect r1-S3 (test aLoadCancelledAfterItsMainBodyFinishedLeavesNothingLoaded; the other test in this file is green and committed
// as AvPlayerEngineLoadEdgesAdvI1Test). Rename the class to AvPlayerEngineLoadEdgesSuspectAdvI1Test before copying it to
// kmptoolkit-audio-player/src/iosTest/kotlin/io/github/jamal_wia/kmptoolkit/audio/player/ (the committed class has the old name), run:
//   ./gradlew :kmptoolkit-audio-player:iosSimulatorArm64Test --tests 'io.github.jamal_wia.kmptoolkit.audio.player.AvPlayerEngineLoadEdgesSuspectAdvI1Test.aLoadCancelledAfterItsMainBodyFinishedLeavesNothingLoaded'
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSThread
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.writeToFile

/**
 * Unit I, round 1 (attack character catalogue): the edges of `load`. `PlaybackEngine`: "load honors cancellation ...
 * Cancelled, it leaves nothing loaded" and "load reports failure by throwing, and must leave nothing playable behind".
 */
@OptIn(ToolkitInternalApi::class, DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class, ExperimentalForeignApi::class)
class AvPlayerEngineLoadEdgesSuspectAdvI1Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    /**
     * "Cancelled, it leaves nothing loaded": the caller is cancelled after the load's main-thread body finished
     * (the session is up and monitored) but before the caller's own dispatcher resumed it. The load then throws
     * `CancellationException`, so the engine must not keep the session.
     */
    @Test
    fun aLoadCancelledAfterItsMainBodyFinishedLeavesNothingLoaded() {
        val engine: AvPlayerEngine = newEngine()
        val caller = newSingleThreadContext("adv-i1-caller")
        val scope = CoroutineScope(SupervisorJob() + caller)
        val gate = AtomicInt(0)
        val blockerRunning = AtomicInt(0)
        val cancelled = AtomicInt(0)
        val succeeded = AtomicInt(0)
        try {
            val loading: Job = scope.launch {
                try {
                    engine.load(AudioSource.File(movie.path))
                    succeeded.value = 1
                } catch (cancellation: CancellationException) {
                    cancelled.value = 1
                    throw cancellation
                }
            }
            // FIFO on the single caller thread: this task starts after the load reached its hop to main, and then
            // keeps the thread busy, so the load's continuation cannot resume until the gate opens.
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

            assertEquals(0, succeeded.value, "control: the cancelled load must not report success")
            assertEquals(1, cancelled.value, "control: the load must see the cancellation")
            assertFalse(engine.hasPlayer, "a cancelled load left its session loaded")
        } finally {
            gate.value = 1
            engine.release()
            scope.cancel()
            caller.close()
            pumpMainSlices(slices = 3) { }
        }
    }

    /** `load` reports failure by throwing and leaves nothing: sources the platform cannot play settle with a failure. */
    @Test
    fun sourcesThatCannotPlayEndTheLoadWithAFailureAndLeaveNothing() = runPumped {
        val directory: String = movie.path.substringBeforeLast("/")
        val empty = "$directory/empty.mov"
        check(NSFileManager.defaultManager.createFileAtPath(empty, contents = null, attributes = null)) { "no file" }
        val garbage = "$directory/garbage.mov"
        check(NSString.create(string = "this is not a movie").writeToFile(garbage, true, NSUTF8StringEncoding, null)) {
            "no file"
        }
        val sources: List<AudioSource> = listOf(
            AudioSource.File(empty),
            AudioSource.File(garbage),
            AudioSource.File("$directory/missing.mov"),
            AudioSource.Remote(""),
            AudioSource.Remote("no-scheme"),
            AudioSource.Remote("file://$directory/missing.mov"),
        )
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        var failures = 0
        sources.forEach { source: AudioSource ->
            val outcome: Result<Unit> = try {
                withTimeout(15_000L) { runCatching { engine.load(source) } }
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError("the load of $source neither returned nor threw within 15 s")
            }
            assertTrue(outcome.isFailure, "the load of $source succeeded")
            assertFalse(engine.hasPlayer, "the failed load of $source left its session behind")
            failures++
        }
        engine.release()
        assertTrue(tearDowns.value <= failures, "more teardowns (${tearDowns.value}) than failed loads ($failures)")

        // Control: a playable source still loads on the same engine afterwards.
        engine.load(AudioSource.File(movie.path))
        assertTrue(engine.durationMs() > 0L, "control: the engine must load a good source after the failures")
        engine.release()
    }

    private companion object {
        const val BLOCK_WAITS: Int = 5_000
        const val BLOCK_WAIT_SECONDS: Double = 0.002
    }
}
