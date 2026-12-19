package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.currentTime
import platform.AVFoundation.rate
import platform.CoreMedia.CMTimeGetSeconds
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * Unit I, round 6 (resource starvation and a hostile engine): guards around the seek-versus-end rules of round 5 on real
 * playback. Contract sentences (`PlaybackEngine`): "A completion describes the playhead when it was reported",
 * "setLooping(true): the engine restarts at the end without onCompleted", "an engine that stops at its end resumes from
 * the seek target".
 */
@OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)
class AvPlayerEngineSeekEndGuardsAdvI6Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create(durationMs = DURATION_MS.toInt())
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private fun <T> onBackground(block: suspend () -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val result: Deferred<T> = scope.async { block() }
            return runBlocking { withTimeout(5_000L) { result.await() } }
        } finally {
            scope.cancel()
        }
    }

    private fun loaded(log: EventLog, looping: Boolean = false): AvPlayerEngine {
        val engine: AvPlayerEngine = newEngine()
        engine.setLooping(looping)
        engine.setListener(log)
        runPumped { engine.load(AudioSource.File(movie.path)) }
        return engine
    }

    private fun AvPlayerEngine.player(): AVPlayer = checkNotNull(loadedPlayer)

    private fun pumpUntilPlaying(engine: AvPlayerEngine) {
        pumpMainUntil("playback to advance") { engine.positionMs() in 100L..(DURATION_MS - 500L) }
    }

    /** The playhead went to the end and then came round again, with nothing reported: the source loops. */
    private fun assertLoopsOn(engine: AvPlayerEngine, log: EventLog) {
        pumpMainUntil("the restarted source to play") { engine.positionMs() in 100L..800L }
        pumpMainUntil("the source to go on playing") { engine.positionMs() > 1_200L }
        pumpMainUntil("the source to wrap once more") { engine.positionMs() in 100L..800L }
        assertTrue(log.outcomes.isEmpty(), "a looping source reported an end: ${log.outcomes}")
    }

    @Test
    fun aPlayingSourceSeekedToItsEndCompletesExactlyOnce() {
        val log = EventLog()
        val engine: AvPlayerEngine = loaded(log)
        engine.start()
        pumpUntilPlaying(engine)
        engine.seekTo(DURATION_MS)
        pumpMainUntil("the completion") { log.outcomes.isNotEmpty() }
        pumpMainSlices(slices = 15) { }
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    @Test
    fun aPlayingLoopingSourceSeekedToItsEndGoesRound() {
        val log = EventLog()
        val engine: AvPlayerEngine = loaded(log, looping = true)
        engine.start()
        pumpUntilPlaying(engine)
        engine.seekTo(DURATION_MS)
        assertLoopsOn(engine, log)
        engine.release()
    }

    /** The case the round 5 advice left open: a looping end queued ahead of a seek exactly to the end. */
    @Test
    fun aLoopingSourceStillGoesRoundAfterAQueuedEndAndASeekToTheEnd() {
        val log = EventLog()
        val engine: AvPlayerEngine = loaded(log, looping = true)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        engine.start()
        pumpUntilPlaying(engine)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackground { engine.seekTo(DURATION_MS) }
        assertLoopsOn(engine, log)
        engine.release()
    }

    /** A real end that main has not processed yet, then a seek from the main thread: the playback goes on from the target. */
    @Test
    fun aRealEndStillQueuedWhenMainSeeksAwayIsSupersededAndTheSourceCompletesLater() {
        val log = EventLog()
        val engine: AvPlayerEngine = loaded(log)
        engine.start()
        pumpUntilPlaying(engine)
        engine.seekTo(DURATION_MS - 300L)
        pumpMainSlices(slices = 3) { }
        val player: AVPlayer = engine.player()
        onBackground {
            while (CMTimeGetSeconds(player.currentTime()) < DURATION_MS / 1_000.0 - 0.001) yield()
        }
        assertTrue(log.outcomes.isEmpty(), "control: main has not turned since the playhead reached the end")
        engine.seekTo(500L)
        pumpMainUntil("the playback to go on from the target") { engine.positionMs() in 700L..1_500L }
        assertTrue(log.outcomes.isEmpty(), "the superseded end was reported: ${log.outcomes}")
        pumpMainUntil("the later real end") { log.outcomes.isNotEmpty() }
        pumpMainSlices(slices = 15) { }
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    /**
     * The same race with its order fixed: the clock stands at the end when the seek is applied, and the end is reported
     * only after the seek has completed.
     */
    @Test
    fun anEndReportedAfterTheSeekThatLeftItCompletedIsNotACompletion() {
        val log = EventLog()
        val engine: AvPlayerEngine = loaded(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        engine.start()
        pumpUntilPlaying(engine)
        val realClock: (AVPlayerItem) -> Long = engine.clockMsOf
        engine.clockMsOf = { DURATION_MS }
        engine.seekTo(500L)
        engine.clockMsOf = realClock
        pumpMainUntil("the seek to complete") { !engine.hasPendingSeek }
        postPlayedToEnd(item)
        assertTrue(log.outcomes.isEmpty(), "the superseded end was reported: ${log.outcomes}")
        pumpMainUntil("the playback to go on from the target") { engine.positionMs() in 700L..1_500L }
        pumpMainUntil("the later real end") { log.outcomes.isNotEmpty() }
        pumpMainSlices(slices = 15) { }
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    /** The report can arrive after two seeks have completed: the second one finds the clock off the end already. */
    @Test
    fun anEndReportedAfterTwoSeeksAwayIsNotACompletion() {
        val log = EventLog()
        val engine: AvPlayerEngine = loaded(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        engine.start()
        pumpUntilPlaying(engine)
        val realClock: (AVPlayerItem) -> Long = engine.clockMsOf
        engine.clockMsOf = { DURATION_MS }
        engine.seekTo(500L)
        engine.clockMsOf = realClock
        pumpMainUntil("the first seek to complete") { !engine.hasPendingSeek }
        engine.seekTo(800L)
        pumpMainUntil("the second seek to complete") { !engine.hasPendingSeek }
        postPlayedToEnd(item)
        assertTrue(log.outcomes.isEmpty(), "the superseded end was reported: ${log.outcomes}")
        pumpMainUntil("the later real end") { log.outcomes.isNotEmpty() }
        pumpMainSlices(slices = 15) { }
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    /** A pause that follows the seek wins over the resume the dropped end asks for. */
    @Test
    fun aPauseAfterTheSupersedingSeekKeepsTheSourcePaused() {
        val log = EventLog()
        val engine: AvPlayerEngine = loaded(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        engine.start()
        pumpUntilPlaying(engine)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackground {
            engine.seekTo(500L)
            engine.pause()
        }
        pumpMainSlices(slices = 20) { }
        assertEquals(0f, engine.player().rate)
        assertTrue(log.outcomes.isEmpty())
        engine.release()
    }

    /** The resume after a dropped end plays at the speed asked for after the seek. */
    @Test
    fun theResumeAfterADroppedEndPlaysAtTheLatestSpeed() {
        val log = EventLog()
        val engine: AvPlayerEngine = loaded(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        engine.start()
        pumpUntilPlaying(engine)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackground {
            engine.seekTo(100L)
            engine.setSpeed(0.5f)
        }
        pumpMainSlices(slices = 10) { }
        assertEquals(0.5f, engine.player().rate)
        engine.release()
    }

    /** After a completion, a seek back or a new speed never starts the player by itself. */
    @Test
    fun nothingStartsACompletedSourceByItself() {
        val log = EventLog()
        val engine: AvPlayerEngine = loaded(log)
        engine.start()
        pumpMainUntil("the completion") { log.outcomes.isNotEmpty() }
        engine.setSpeed(2.0f)
        engine.seekTo(500L)
        pumpMainSlices(slices = 30) { }
        assertEquals(0f, engine.player().rate)
        assertEquals(500L, engine.positionMs())
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    /** Thirty live engines at once all load and answer; after their release another load works. */
    @Test
    fun manyLiveEnginesLoadSideBySide() {
        val engines: List<AvPlayerEngine> = List(30) { newEngine() }
        var tornDown = 0
        engines.forEach { engine: AvPlayerEngine ->
            engine.tearDownObserver = { tornDown++ }
            runPumped { engine.load(AudioSource.File(movie.path)) }
        }
        engines.forEach { engine: AvPlayerEngine -> assertEquals(DURATION_MS, engine.durationMs()) }
        assertEquals(0, tornDown, "control: all are live")
        engines.forEach { engine: AvPlayerEngine -> engine.release() }
        assertEquals(30, tornDown)
        val after: AvPlayerEngine = newEngine()
        runPumped { after.load(AudioSource.File(movie.path)) }
        assertEquals(DURATION_MS, after.durationMs())
        after.release()
    }

    private companion object {
        const val DURATION_MS: Long = 2_000L
    }
}
