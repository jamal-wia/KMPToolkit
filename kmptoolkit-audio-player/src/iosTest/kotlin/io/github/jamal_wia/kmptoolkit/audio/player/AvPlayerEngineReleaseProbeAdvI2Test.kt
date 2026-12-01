// r2-S1, r2-S2, r2-S3 (unit I round 2): three failing tests of the iOS audio engine, one class.
// Copy to kmptoolkit-audio-player/src/iosTest/kotlin/io/github/jamal_wia/kmptoolkit/audio/player/AvPlayerEngineReleaseProbeAdvI2Test.kt and run
//   ./gradlew :kmptoolkit-audio-player:iosSimulatorArm64Test --rerun --tests 'io.github.jamal_wia.kmptoolkit.audio.player.AvPlayerEngineReleaseProbeAdvI2Test'
// S1 anEndNotificationOfAStillLoadingItemIsNotReportedAsACompletion
// S2 aFailureArrivingBeforeAFinishedLoadHasReturnedToItsCallerIsNotReportedThroughTheListener
// S3 aReleasedSessionsPlayerHoldsNoItemAfterTheTeardown
package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.currentItem

/**
 * Unit I, round 2: probes whose verdict is less certain than the chaos class (kept apart so a failing one can leave
 * without touching the committed tests). `AvPlayerEngine` KDoc: "release ... tears it down on the main queue"; a torn
 * down session must not stay reachable; `PlaybackEngineListener`: "Failures raised while loading are thrown from load".
 */
@OptIn(ToolkitInternalApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class, ExperimentalForeignApi::class, ExperimentalNativeApi::class, NativeRuntimeApi::class)
class AvPlayerEngineReleaseProbeAdvI2Test {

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

    /**
     * `PlaybackEngineListener` KDoc: "Failures raised while loading are thrown from load instead" and `onFailed`: "An
     * engine must not call it while load is still running". The end-of-item notification of a session that is still
     * loading is the same kind of event: the source is not loaded yet, nothing may be reported for it.
     */
    @Test
    fun anEndNotificationOfAStillLoadingItemIsNotReportedAsACompletion() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.itemStatusOf = { _: AVPlayerItem -> platform.AVFoundation.AVPlayerItemStatusUnknown }
        val waiting: Deferred<Result<Unit>> = async { runCatching { engine.load(AudioSource.File(movie.path)) } }
        awaitCondition("the parked load to hold a session") { engine.hasPlayer }
        val item: AVPlayerItem = withContext(Dispatchers.Main) { checkNotNull(engine.loadedItem) }
        postPlayedToEnd(item)
        postFailureWithoutError(item)
        drainMain()
        assertFalse(waiting.isCompleted, "control: the load is still running")
        assertEquals(emptyList(), log.outcomes, "something was reported for an item whose load is still running")
        waiting.cancel()
        waiting.join()
        engine.release()
        assertTrue(!engine.hasPlayer)
    }

    /**
     * `PlaybackEngineListener.onFailed`: "An engine must not call it while load is still running". The load's
     * main-thread body has finished but its caller has not been resumed yet (a busy caller thread), so `load()` has not
     * returned; a failure notification arriving in that window must not be reported as an `onFailed` call.
     */
    @Test
    fun aFailureArrivingBeforeAFinishedLoadHasReturnedToItsCallerIsNotReportedThroughTheListener() {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val caller = kotlinx.coroutines.newSingleThreadContext("adv-i2-window-caller")
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + caller)
        val gate = AtomicInt(0)
        val blockerRunning = AtomicInt(0)
        try {
            // The cleanup below opens the gate and releases while the caller may already resume, and then `load` throws
            // the very failure this test posted; that outcome is expected and is recorded here instead of escaping the launch.
            val loadOutcome: kotlinx.coroutines.flow.MutableStateFlow<Result<Unit>?> = kotlinx.coroutines.flow.MutableStateFlow(null)
            val loading: kotlinx.coroutines.Job = scope.launch {
                loadOutcome.value = runCatching { engine.load(AudioSource.File(movie.path)) }
            }
            val blocker: kotlinx.coroutines.Job = scope.launch {
                blockerRunning.value = 1
                var waits = 0
                while (gate.value == 0) {
                    check(waits++ < 5_000) { "Timed out: the gate" }
                    platform.Foundation.NSThread.sleepForTimeInterval(0.002)
                }
            }
            pumpMainUntil("the blocker to hold the caller thread") { blockerRunning.value == 1 }
            pumpMainUntil("the load's main-thread body to finish") { engine.durationMs() > 0L }
            assertFalse(loading.isCompleted, "control: load() has not returned to its caller yet")
            postFailure(checkNotNull(engine.loadedItem), "adv.i2.window", 5)
            pumpMainSlices(slices = 5) { }
            assertFalse(loading.isCompleted, "control: load() still has not returned")
            assertEquals(emptyList(), log.outcomes, "onFailed was called while load() had not returned")
        } finally {
            gate.value = 1
            engine.release()
            scope.cancel()
            caller.close()
            pumpMainSlices(slices = 3) { }
        }
    }

    /**
     * docs/kmptoolkit-audio-player/05-platform-notes.md: a `release()` or a failed or cancelled load "releases its
     * `AVPlayer`, item and end-of-item observer at once, as the Android engine does with its `MediaPlayer`" (and the
     * teardown's own KDoc: "paused and empty of work"). Once the teardown ran, the player holds no item any more, so
     * nothing the item was doing (buffering a stream, decoding) outlives `release()` until the garbage collector runs.
     * Control: the same player holds its item while the session lives.
     */
    @Test
    fun aReleasedSessionsPlayerHoldsNoItemAfterTheTeardown() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        engine.load(AudioSource.File(movie.path))
        val player: AVPlayer = withContext(Dispatchers.Main) { checkNotNull(engine.loadedPlayer) }
        val heldWhileLive: Boolean = withContext(Dispatchers.Main) { player.currentItem != null }
        assertTrue(heldWhileLive, "control: a live session's player holds its item")
        engine.release()
        awaitCondition("the teardown") { tearDowns.value == 1 }
        drainMain()
        val heldAfter: Boolean = withContext(Dispatchers.Main) { player.currentItem != null }
        assertFalse(heldAfter, "the released session's AVPlayer still holds its AVPlayerItem after the teardown")
    }
}
