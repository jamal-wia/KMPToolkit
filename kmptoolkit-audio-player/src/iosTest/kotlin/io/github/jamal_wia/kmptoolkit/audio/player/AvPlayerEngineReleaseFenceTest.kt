package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.Foundation.NSThread

/**
 * The release fence (advice-2, PLAN 3.2.2): a listener call already running on another thread has returned before
 * `release()` returns, and `release()` still never waits for the main thread. The engine's `callbackLock` makes the
 * "still current" check and the listener call one step with respect to the swap in `release()`.
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineReleaseFenceTest {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private suspend fun AvPlayerEngine.itemOnMain(): AVPlayerItem =
        withContext(Dispatchers.Main) { checkNotNull(loadedItem) { "no item loaded" } }

    private fun <T> onBackgroundWhileMainIsBlocked(block: () -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val result: Deferred<T> = scope.async { block() }
            return runBlocking { withTimeout(5_000L) { result.await() } }
        } finally {
            scope.cancel()
        }
    }

    /** Blocks the calling thread until [condition] holds; bounded by a count of short waits, fails after it. */
    private fun blockUntil(message: String, condition: () -> Boolean) {
        var waits = 0
        while (!condition()) {
            check(waits++ < BLOCK_WAITS) { "Timed out: $message" }
            NSThread.sleepForTimeInterval(BLOCK_WAIT_SECONDS)
        }
    }

    private fun tearDownLog(engine: AvPlayerEngine): MutableStateFlow<List<Boolean>> {
        val tearDowns: MutableStateFlow<List<Boolean>> = MutableStateFlow(emptyList())
        engine.tearDownObserver = { tearDowns.update { it + NSThread.isMainThread } }
        return tearDowns
    }

    @Test
    fun aBackgroundReleaseWaitsForAListenerCallAlreadyRunningOnMain() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: MutableStateFlow<List<Boolean>> = tearDownLog(engine)
        val entered = AtomicInt(0)
        val releaseStarted = AtomicInt(0)
        val releaseReturned = AtomicInt(0)
        val returnedDuringCall = AtomicInt(-1)
        engine.setListener(
            object : PlaybackEngineListener {
                override fun onCompleted() {
                    entered.value = 1
                    blockUntil("the background release to start") { releaseStarted.value == 1 }
                    // One-sided: a release that does not wait returns while this sleeps; a slow thread only
                    // makes the test greener, never red.
                    NSThread.sleepForTimeInterval(SLOW_CALL_SECONDS)
                    returnedDuringCall.value = releaseReturned.value
                }

                override fun onFailed(cause: Throwable) = Unit

                override fun onBufferingChanged(isBuffering: Boolean) = Unit
            },
        )
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = engine.itemOnMain()

        val released: Deferred<Unit> = async(Dispatchers.Default) {
            awaitCondition("the listener call to be running") { entered.value == 1 }
            releaseStarted.value = 1
            engine.release()
            releaseReturned.value = 1
        }
        postPlayedToEnd(item)
        released.await()

        assertEquals(0, returnedDuringCall.value, "release() returned while a listener call was still running")
        assertFalse(engine.hasPlayer)
        awaitCondition("the teardown on the main queue") { tearDowns.value.isNotEmpty() }
        withContext(Dispatchers.Main) { }
        assertEquals(listOf(true), tearDowns.value, "the teardown must run once, on the main thread")
    }

    @Test
    fun aCallThatEntersAfterABackgroundReleaseReturnedReportsNothing() {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        runPumped { engine.load(AudioSource.File(movie.path)) }
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)

        onBackgroundWhileMainIsBlocked { engine.release() } // returned while main is not turning
        postPlayedToEnd(item)
        engine.itemStatusOf = { AVPlayerItemStatusFailed }
        engine.stalledOf = { _: AVPlayer -> true }
        runPumped { awaitMonitorIntervals(movie.path) }

        assertEquals(emptyList(), log.all, "a call entered after release() had returned")
    }

    @Test
    fun aListenerReleasingInlineFromOnCompletedDoesNotDeadlockAndTearsDownOnce() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: MutableStateFlow<List<Boolean>> = tearDownLog(engine)
        val calls = AtomicInt(0)
        engine.setListener(
            object : PlaybackEngineListener {
                override fun onCompleted() {
                    calls.addAndGet(1)
                    engine.release() // reentrant: the lock is held by this very thread
                }

                override fun onFailed(cause: Throwable) = Unit

                override fun onBufferingChanged(isBuffering: Boolean) = Unit
            },
        )
        engine.load(AudioSource.File(movie.path))
        postPlayedToEnd(engine.itemOnMain())

        withTimeout(5_000L) {
            awaitCondition("the inline release") { !engine.hasPlayer }
            awaitCondition("the teardown on the main queue") { tearDowns.value.isNotEmpty() }
        }
        repeat(5) { withContext(Dispatchers.Main) { } }
        assertEquals(1, calls.value)
        assertEquals(listOf(true), tearDowns.value, "the session must be torn down exactly once, on the main thread")
    }

    @Test
    fun aReleaseHoldingTheStateMachineLockAndAListenerSubmittingOnMainDoNotDeadlock() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val gate = StateMachineLock()
        val inGate = AtomicInt(0)
        val inListener = AtomicInt(0)
        val submittedRan = AtomicInt(0)
        val submittedOnMain = AtomicInt(-1)
        val releaseReturned = AtomicInt(0)
        engine.setListener(
            object : PlaybackEngineListener {
                override fun onCompleted() {
                    inListener.value = 1
                    gate.submit {
                        submittedOnMain.value = if (NSThread.isMainThread) 1 else 0
                        submittedRan.value = 1
                    }
                }

                override fun onFailed(cause: Throwable) = Unit

                override fun onBufferingChanged(isBuffering: Boolean) = Unit
            },
        )
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = engine.itemOnMain()

        val released: Deferred<Unit> = async(Dispatchers.Default) {
            gate.exclusive {
                inGate.value = 1
                blockUntil("main to be inside the listener") { inListener.value == 1 }
                engine.release()
                releaseReturned.value = 1
            }
        }
        awaitCondition("the background thread inside the gate") { inGate.value == 1 }
        postPlayedToEnd(item)
        withTimeout(5_000L) { released.await() }

        assertEquals(1, releaseReturned.value)
        assertEquals(1, submittedRan.value, "the submitted action never ran")
        assertEquals(0, submittedOnMain.value, "the submitted action is drained by the thread holding the gate")
        assertTrue(!engine.hasPlayer)
    }

    private companion object {
        const val BLOCK_WAITS: Int = 2_500
        const val BLOCK_WAIT_SECONDS: Double = 0.002
        const val SLOW_CALL_SECONDS: Double = 0.2
    }
}
