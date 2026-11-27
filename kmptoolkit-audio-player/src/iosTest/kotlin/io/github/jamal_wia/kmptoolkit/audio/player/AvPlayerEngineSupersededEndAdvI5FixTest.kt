package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.pause
import platform.AVFoundation.rate
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * Unit I, round 5 fix: the real completions an accepted seek must not swallow, and what the engine does with the end
 * it drops (`PlaybackEngine`, "A completion describes the playhead when it was reported": an end that a seek away
 * from the end, already called, has superseded is not reported; a seek to or past the end is a real completion).
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineSupersededEndAdvI5FixTest {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create(durationMs = 2_000)
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private fun <T> onBackgroundWhileMainIsBlocked(block: () -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val result: Deferred<T> = scope.async { block() }
            return runBlocking { withTimeout(5_000L) { result.await() } }
        } finally {
            scope.cancel()
        }
    }

    private fun loadedEngine(log: EventLog, looping: Boolean = false): AvPlayerEngine {
        val engine: AvPlayerEngine = newEngine()
        engine.setLooping(looping)
        engine.setListener(log)
        runPumped { engine.load(AudioSource.File(movie.path)) }
        return engine
    }

    /** A seek exactly to the end does not supersede the end: the queued end is a real completion. */
    @Test
    fun anEndQueuedBeforeAnAcceptedSeekToTheEndIsStillReported() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedEngine(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackgroundWhileMainIsBlocked { engine.seekTo(2_000L) }
        pumpMainUntil("the end to be reported") { log.outcomes.isNotEmpty() }
        pumpMainSlices(slices = 5) { }
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    /** A seek past the end (the saturated skip of an unknown length) is not away from the end either. */
    @Test
    fun anEndQueuedBeforeAnAcceptedSeekPastTheEndIsStillReported() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedEngine(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackgroundWhileMainIsBlocked { engine.seekTo(60_000L) }
        pumpMainUntil("the end to be reported") { log.outcomes.isNotEmpty() }
        pumpMainSlices(slices = 5) { }
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    /** A seek that finished before the end arrives does not hold it back, and a dropped end is not remembered. */
    @Test
    fun aDroppedEndDoesNotHoldBackTheNextRealEnd() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedEngine(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackgroundWhileMainIsBlocked { engine.seekTo(500L) }
        pumpMainSlices(slices = 25) { }
        assertTrue(log.outcomes.isEmpty(), "the superseded end was reported: ${log.outcomes}")
        postPlayedToEnd(item)
        pumpMainUntil("the later end to be reported") { log.outcomes.isNotEmpty() }
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    /** The dropped end paused the native player; an app that was playing keeps playing from the seek target. */
    @Test
    fun aPlayingSourceKeepsPlayingAfterADroppedEnd() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedEngine(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        engine.start()
        pumpMainSlices(slices = 3) { }
        dispatch_async(dispatch_get_main_queue()) {
            checkNotNull(engine.loadedPlayer).pause()
            postPlayedToEnd(item)
        }
        onBackgroundWhileMainIsBlocked { engine.seekTo(500L) }
        pumpMainSlices(slices = 15) { }
        assertTrue(log.outcomes.isEmpty(), "the superseded end was reported: ${log.outcomes}")
        assertTrue(
            checkNotNull(engine.loadedPlayer).rate != 0f,
            "the player that was playing stayed paused after the end the seek superseded",
        )
        engine.release()
    }

    /** A paused source stays paused: the dropped end must not start it. */
    @Test
    fun aPausedSourceStaysPausedAfterADroppedEnd() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedEngine(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackgroundWhileMainIsBlocked { engine.seekTo(500L) }
        pumpMainSlices(slices = 15) { }
        assertEquals(0f, checkNotNull(engine.loadedPlayer).rate)
        assertTrue(log.outcomes.isEmpty())
        engine.release()
    }

    /** Looping and paused: the seek to the end is the later call, so the source stays there, reporting nothing. */
    @Test
    fun aLoopingEndQueuedBeforeAnAcceptedSeekToTheEndLeavesAPausedSourceAtTheEnd() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedEngine(log, looping = true)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackgroundWhileMainIsBlocked { engine.seekTo(2_000L) }
        pumpMainSlices(slices = 15) { }
        assertTrue(log.outcomes.isEmpty(), "a looping source reported an end: ${log.outcomes}")
        assertEquals(2_000L, engine.positionMs())
        engine.release()
    }

    /** Looping, the seek lands behind the restart and wins: the playhead settles at the target (hold kept). */
    @Test
    fun aLoopingEndQueuedBeforeAnAcceptedSeekAwayKeepsTheTargetAsThePlayhead() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedEngine(log, looping = true)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackgroundWhileMainIsBlocked { engine.seekTo(1_000L) }
        assertEquals(1_000L, engine.positionMs())
        pumpMainSlices(slices = 1) { }
        assertEquals(1_000L, engine.positionMs())
        pumpMainSlices(slices = 25) { }
        assertTrue(engine.positionMs() in 980L..1_400L, "settled at ${engine.positionMs()}")
        assertTrue(log.outcomes.isEmpty())
        engine.release()
    }

    /** A real completion survives a seek near the end: real playback, no posted notification (round-5 advice R3). */
    @Test
    fun aSeekNearTheEndOfAPlayingSourceStillEndsInExactlyOneCompletion() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedEngine(log)
        engine.start()
        onBackgroundWhileMainIsBlocked { engine.seekTo(1_950L) }
        pumpMainUntil("the real completion") { log.outcomes.isNotEmpty() }
        pumpMainSlices(slices = 15) { }
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    /** Control of the test above: the same real playback after a seek well before the end completes once too. */
    @Test
    fun aSeekEarlyInAPlayingSourceStillEndsInExactlyOneCompletion() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedEngine(log)
        engine.start()
        onBackgroundWhileMainIsBlocked { engine.seekTo(500L) }
        pumpMainUntil("the real completion") { log.outcomes.isNotEmpty() }
        pumpMainSlices(slices = 15) { }
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }
}
