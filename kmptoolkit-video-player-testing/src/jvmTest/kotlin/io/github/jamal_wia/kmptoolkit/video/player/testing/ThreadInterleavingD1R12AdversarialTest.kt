package io.github.jamal_wia.kmptoolkit.video.player.testing

import io.github.jamal_wia.kmptoolkit.testsupport.stateCell
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerConfig
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerState
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.createVideoPlayer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * D1 round 12, Q2: real threads. A platform-thread engine callback racing the consumer's calls, over the transition
 * under the lock and the queued-callback drain at depth 0 (`04-api-reference.md` "Threading": "An engine event that arrives
 * while a call is running is applied right after it"; every engine call is serialized, "never two at once"). The hard
 * bounds are real-time failures with their own message; every wait is a latch or a barrier, no sleep.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ThreadInterleavingD1R12AdversarialTest {

    /** An engine that fails the test when two of its calls overlap, when it is called after dispose, or when it has no source and is started. */
    private class SerialEngine : VideoPlaybackEngine {
        // A fresh holder per write: an equal (equals()) listener must replace the old one, as the volatile field did.
        private class SinkSlot(val listener: VideoPlaybackEngineListener?)
        private val sinkCell: MutableStateFlow<SinkSlot> = MutableStateFlow(SinkSlot(null))
        var sink: VideoPlaybackEngineListener?
            get() = sinkCell.value.listener
            set(value) { sinkCell.value = SinkSlot(value) }
        val inCall: AtomicInteger = AtomicInteger(0)
        val violations: ConcurrentLinkedQueue<String> = ConcurrentLinkedQueue()
        var disposed: Boolean by stateCell(false)
        var started: Boolean by stateCell(false)
        var position: Long by stateCell(0L)
        var loadAction: suspend () -> Unit = {}
        val releases: AtomicInteger = AtomicInteger(0)
        val loads: AtomicInteger = AtomicInteger(0)
        val log: ConcurrentLinkedQueue<String> = ConcurrentLinkedQueue()

        private inline fun <T> call(name: String, block: () -> T): T {
            if (inCall.incrementAndGet() != 1) violations += "$name overlapped another engine call"
            if (disposed) violations += "$name after dispose"
            log += name
            try {
                return block()
            } finally {
                inCall.decrementAndGet()
            }
        }

        override fun setListener(listener: VideoPlaybackEngineListener?) = call("setListener") { sink = listener }
        override suspend fun load(source: VideoSource) {
            // load runs suspended outside the lock by design; it is not part of the overlap count, but it is never after dispose.
            loads.incrementAndGet()
            log += "load"
            if (disposed) violations += "load after dispose"
            loadAction()
        }
        override fun start() = call("start") { started = true }
        override fun pause() = call("pause") { started = false }
        override fun seekTo(positionMs: Long) = call("seek") { position = positionMs }
        override fun setSpeed(speed: Float) = call("speed") {}
        override fun setVolume(volume: Float) = call("volume") {}
        override fun setLooping(looping: Boolean) = call("looping") {}
        override fun durationMs(): Long = 10_000L
        override fun positionMs(): Long = call("positionMs") { position }
        override fun bufferedPositionMs(): Long = call("bufferedMs") { 0L }
        override fun release() = call("release") { releases.incrementAndGet(); started = false }
        override fun dispose() = call("dispose") { disposed = true }
    }

    private val source: VideoSource = VideoSource.Remote("https://example.test/a.mp4")

    private fun newPlayer(engine: SerialEngine): VideoPlayer =
        createVideoPlayer(engine, VideoPlayerConfig(positionUpdateIntervalMs = 1L), Dispatchers.Default)

    private fun joinOrFail(thread: Thread, what: String) {
        thread.join(30_000L)
        if (thread.isAlive) throw AssertionError("$what did not finish within 30 s: deadlock or hang")
    }

    /** An engine callback arrives from another thread while a collector of stateFlow is inside the update and calls the player. */
    @Test
    fun `a callback from another thread during a collector's nested call is applied after the transition`() {
        for (kind in listOf("completed", "failed")) {
            val engine = SerialEngine()
            val player: VideoPlayer = newPlayer(engine)
            val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
            try {
                runBlocking { withTimeout(10_000L) { player.prepare(source) } }
                player.play()
                val inside = CountDownLatch(1)
                val reported = CountDownLatch(1)
                val cause: Throwable = IllegalStateException("scripted $kind failure")
                var fired = false
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    player.stateFlow.drop(1).collect {
                        if (!fired) {
                            fired = true
                            inside.countDown()
                            // The consumer thread is inside the transition holding the lock; wait until the other thread has
                            // submitted its callback (submit never blocks), then call the player from inside the update.
                            if (!reported.await(10, TimeUnit.SECONDS)) throw AssertionError("the callback thread never returned from the callback: it blocked")
                            player.pause()
                        }
                    }
                }
                val callbackThread = Thread {
                    inside.await(10, TimeUnit.SECONDS)
                    val sink: VideoPlaybackEngineListener = checkNotNull(engine.sink)
                    engine.position = 10_000L
                    if (kind == "completed") sink.onCompleted() else sink.onFailed(cause)
                    reported.countDown()
                }
                callbackThread.start()
                player.seekTo(5_000L) // the write of Playing(5000) wakes the collector; it pauses; the callback is queued behind
                joinOrFail(callbackThread, "callback thread ($kind)")
                val expected: VideoPlayerState =
                    if (kind == "completed") VideoPlayerState.Completed(10_000L) else VideoPlayerState.Error(cause)
                assertEquals(expected, player.stateFlow.value, "$kind: the collector's pause stands and the callback lands on it afterwards; log ${engine.log.toList()}")
                assertTrue(!engine.started, "$kind: the pause is not undone, the engine stays stopped")
            } finally {
                scope.cancel()
                player.release()
            }
            assertTrue(engine.violations.isEmpty(), "$kind: ${engine.violations.toList()}")
        }
    }

    /** A load that ignores cancellation: unload and release return at once and the engine is freed only after the load returns. */
    @Test
    fun `a load that ignores cancellation is freed after it returns by unload and by release`() {
        for (finalCall in listOf("unload", "release")) {
            val engine = SerialEngine()
            val gate = CompletableDeferred<Unit>()
            val entered = CountDownLatch(1)
            engine.loadAction = {
                entered.countDown()
                withContext(NonCancellable) { gate.await() }
            }
            val player: VideoPlayer = newPlayer(engine)
            val prepared = CountDownLatch(1)
            val prepareThread = Thread {
                try {
                    runBlocking { player.prepare(source) }
                } catch (_: Throwable) {
                    // a cancelled prepare may rethrow; the state is judged below
                } finally {
                    prepared.countDown()
                }
            }
            try {
                prepareThread.start()
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the load never started")
                assertEquals(VideoPlayerState.Preparing, player.stateFlow.value)
                // The platform keeps a reference to the listener it was given, as a real engine does.
                val sink: VideoPlaybackEngineListener = checkNotNull(engine.sink)
                if (finalCall == "unload") player.unload() else player.release()
                // Returned without waiting for the stuck load: the state is already Idle and the engine has not been freed yet.
                assertEquals(VideoPlayerState.Idle, player.stateFlow.value, "$finalCall: Idle at once")
                assertEquals(0, engine.releases.get(), "$finalCall: the engine is not freed under a running load")
                // A callback from another thread while the load still runs (and the source is dropped): ignored.
                sink.onFailed(IllegalStateException("late"))
                sink.onBufferingChanged(true)
                assertEquals(VideoPlayerState.Idle, player.stateFlow.value, "$finalCall: reports of a dropped source change nothing")
                gate.complete(Unit)
                assertTrue(prepared.await(10, TimeUnit.SECONDS), "$finalCall: prepare never returned after the load returned")
                assertEquals(VideoPlayerState.Idle, player.stateFlow.value, "$finalCall: the abandoned prepare writes nothing")
                assertEquals(1, engine.releases.get(), "$finalCall: the engine is freed exactly once after the load returned; log ${engine.log.toList()}")
                if (finalCall == "unload") {
                    engine.loadAction = {}
                    runBlocking { withTimeout(10_000L) { player.prepare(source) } }
                    assertEquals(VideoPlayerState.Ready(10_000L), player.stateFlow.value, "the next prepare works")
                }
            } finally {
                gate.complete(Unit)
                player.release()
                joinOrFail(prepareThread, "prepare thread ($finalCall)")
            }
            assertEquals(1, engine.log.count { it == "dispose" }, "$finalCall: dispose exactly once")
            assertTrue(engine.violations.isEmpty(), "$finalCall: ${engine.violations.toList()}")
        }
    }
}
