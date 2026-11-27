package io.github.jamal_wia.kmptoolkit.video.player

import kotlin.concurrent.AtomicInt
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.currentItem
import platform.Foundation.NSBundle
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSThread

/**
 * Release-window gaps of the iOS video engine (see the known issue in `docs/kmptoolkit-video-player/05-platform-notes.md`,
 * iOS section). The `VideoPlaybackEngine` KDoc says "Never call the listener after
 * release, including callbacks already queued on a platform thread; a call already running on another thread has
 * returned before release returns", and `release` "frees the loaded source": a load that is still on its way to the main
 * thread when another thread releases must not end up holding a live session. The three tests marked `@Ignore` are red on
 * 6.0.0 and 7.0.0 alike; the fix is left for a later release, which removes the annotations.
 */
@OptIn(ExperimentalForeignApi::class, DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class AvPlayerVideoEngineReleaseWindowAdvI1Test {

    private val movie: String by lazy { writeTestMovie("kmptoolkit-video-player-ios-advi1") }

    private fun newEngine(): AvPlayerVideoEngine = AvPlayerVideoEngine(
        assetBundle = NSBundle.mainBundle,
        assetSubdirectories = emptyList(),
        managesAudioSession = false,
    )

    /** release: "frees the loaded source" - a release from another thread while the load waits for main ends the load. */
    @Ignore // Pre-existing behaviour, not yet fixed; see "Known issue" under iOS in docs/kmptoolkit-video-player/05-platform-notes.md
    @Test
    fun `a release from a background thread before the load reaches main ends the load and leaves no session`() {
        val path: String = movie
        val engine: AvPlayerVideoEngine = newEngine()
        // Unconfined: the load runs on this (main) thread up to its hop to Dispatchers.Main, dispatched to the main
        // queue, which does not turn until this test pumps it.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val loading: Deferred<Result<Unit>> =
                scope.async { runCatching { engine.load(VideoSource.File(path)) } }
            assertFalse(loading.isCompleted, "control: the load is parked on its hop to main")

            onBackgroundThread { engine.release() }
            assertTrue(pumpMainLoopUntil(20.0) { loading.isCompleted }, "the released load never settled")

            val outcome: Result<Unit> = loading.getCompleted()
            val liveDuration: Long = engine.durationMs()
            assertTrue(
                outcome.isFailure && liveDuration == 0L,
                "a load released from another thread while in flight succeeded anyway " +
                    "(load ${if (outcome.isSuccess) "returned" else "threw"}, duration $liveDuration ms)",
            )
        } finally {
            engine.release()
            scope.cancel()
            pumpMainLoopUntil(0.1) { false }
        }
    }

    /** Control: the same window closed by a main-thread release is handled (the release sees no session either). */
    @Test
    fun `a load that nobody releases succeeds from the same parked state`() {
        val path: String = movie
        val engine: AvPlayerVideoEngine = newEngine()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val loading: Deferred<Result<Unit>> =
                scope.async { runCatching { engine.load(VideoSource.File(path)) } }
            assertFalse(loading.isCompleted, "control: the load is parked on its hop to main")
            assertTrue(pumpMainLoopUntil(20.0) { loading.isCompleted }, "the load never settled")
            assertTrue(loading.getCompleted().isSuccess, "control: an unreleased load must succeed")
            assertTrue(engine.durationMs() > 0L, "control: the loaded source reports its length")
        } finally {
            engine.release()
            scope.cancel()
            pumpMainLoopUntil(0.1) { false }
        }
    }

    /**
     * release: "a call already running on another thread has returned before release returns" - a background release
     * must wait for a listener call that is already running on the main thread.
     */
    @Ignore // Pre-existing behaviour, not yet fixed; see "Known issue" under iOS in docs/kmptoolkit-video-player/05-platform-notes.md
    @Test
    fun `a background release waits for a listener call already running on main`() {
        val path: String = movie
        val engine: AvPlayerVideoEngine = newEngine()
        val entered = AtomicInt(0)
        val releaseStarted = AtomicInt(0)
        val releaseReturned = AtomicInt(0)
        val returnedDuringCall = AtomicInt(-1)
        engine.setListener(
            object : VideoPlaybackEngineListener {
                override fun onCompleted() {
                    entered.value = 1
                    var waits = 0
                    while (releaseStarted.value == 0) {
                        check(waits++ < BLOCK_WAITS) { "Timed out: the background release to start" }
                        NSThread.sleepForTimeInterval(BLOCK_WAIT_SECONDS)
                    }
                    // One-sided: a release that does not wait returns while this sleeps; a slow thread only makes the
                    // test greener, never red.
                    NSThread.sleepForTimeInterval(SLOW_CALL_SECONDS)
                    returnedDuringCall.value = releaseReturned.value
                }

                override fun onFailed(cause: Throwable) = Unit
                override fun onBufferingChanged(isBuffering: Boolean) = Unit
                override fun onVideoSizeChanged(size: VideoSize?) = Unit
            },
        )
        try {
            runOnMainLoop {
                engine.load(VideoSource.File(path))
                val item: AVPlayerItem = assertNotNull(engine.player.currentItem)
                val released: Deferred<Unit> = async(Dispatchers.Default) {
                    assertTrue(awaitCondition(10_000L) { entered.value == 1 }, "the listener call never started")
                    releaseStarted.value = 1
                    engine.release()
                    releaseReturned.value = 1
                }
                NSNotificationCenter.defaultCenter.postNotificationName(
                    AVPlayerItemDidPlayToEndTimeNotification!!,
                    `object` = item,
                    userInfo = null,
                )
                released.await()
            }
            assertEquals(0, returnedDuringCall.value, "release() returned while a listener call was still running")
        } finally {
            engine.release()
        }
    }

    /**
     * `VideoPlaybackEngine`: a cancelled load leaves nothing loaded. The caller is cancelled after the load's main-thread
     * body finished but before the caller's dispatcher resumed it, so `load` throws `CancellationException`.
     */
    @Ignore // Pre-existing behaviour, not yet fixed; see "Known issue" under iOS in docs/kmptoolkit-video-player/05-platform-notes.md
    @Test
    fun `a load cancelled after its main body finished leaves nothing loaded`() {
        val path: String = movie
        val engine: AvPlayerVideoEngine = newEngine()
        val caller = newSingleThreadContext("adv-i1-video-caller")
        val scope = CoroutineScope(SupervisorJob() + caller)
        val gate = AtomicInt(0)
        val blockerRunning = AtomicInt(0)
        val cancelled = AtomicInt(0)
        val succeeded = AtomicInt(0)
        try {
            val loading: Job = scope.launch {
                try {
                    engine.load(VideoSource.File(path))
                    succeeded.value = 1
                } catch (cancellation: CancellationException) {
                    cancelled.value = 1
                    throw cancellation
                }
            }
            val blocker: Job = scope.launch {
                blockerRunning.value = 1
                var waits = 0
                while (gate.value == 0) {
                    check(waits++ < BLOCK_WAITS) { "Timed out: the gate" }
                    NSThread.sleepForTimeInterval(BLOCK_WAIT_SECONDS)
                }
            }
            assertTrue(pumpMainLoopUntil(20.0) { blockerRunning.value == 1 }, "the blocker never held the caller thread")
            assertTrue(pumpMainLoopUntil(20.0) { engine.durationMs() > 0L }, "the load's main body never finished")

            loading.cancel()
            gate.value = 1
            assertTrue(pumpMainLoopUntil(20.0) { loading.isCompleted && blocker.isCompleted }, "the load never settled")

            assertEquals(0, succeeded.value, "control: the cancelled load must not report success")
            assertEquals(1, cancelled.value, "control: the load must see the cancellation")
            assertEquals(0L, engine.durationMs(), "a cancelled load left its session loaded")
        } finally {
            gate.value = 1
            engine.release()
            scope.cancel()
            caller.close()
            pumpMainLoopUntil(0.1) { false }
        }
    }

    private companion object {
        const val BLOCK_WAITS: Int = 2_500
        const val BLOCK_WAIT_SECONDS: Double = 0.002
        const val SLOW_CALL_SECONDS: Double = 0.2
    }
}
