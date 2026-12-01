// r5-S1 (breaker adv-i-r5). Copy into kmptoolkit-audio-player/src/iosTest/kotlin/io/github/jamal_wia/kmptoolkit/audio/player/ and run:
// cd WT/adv-i-r5 && ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-audio-player:iosSimulatorArm64Test --rerun \
//   --tests 'io.github.jamal_wia.kmptoolkit.audio.player.AvPlayerEngineSuspectsAdvI5Test'
// Red: the two "...IsNotReported" tests (the controls and the over-fix guard in the file are green). Needs the committed IosEngineTestSupport.kt.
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
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * Unit I, round 5 (catalogue + concurrency-storm): a seek the engine accepted supersedes an end that is still queued.
 * Sentence (`PlaybackEngine`, "A completion describes the playhead when it was reported"): "an engine that hands its
 * calls or its events to another thread must not report an end that a [seekTo] away from the end, already called,
 * has superseded (even if that seek has not been applied yet)". The iOS engine hands every end to the main queue, and
 * its seekTo applies on main later, so an end queued on main before a seek from another thread must not be reported.
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineSuspectsAdvI5Test {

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

    private fun loadedEngine(log: EventLog): AvPlayerEngine {
        val engine: AvPlayerEngine = newEngine()
        engine.setListener(log)
        runPumped { engine.load(AudioSource.File(movie.path)) }
        return engine
    }

    /**
     * Control: with no seek the end is reported exactly once. A notification posted on the main thread to the engine's
     * main-queue observer runs inline, so the end is reported before the post returns.
     */
    @Test
    fun theControlWithoutASeekReportsTheEndOnce() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedEngine(log)
        postPlayedToEnd(checkNotNull(engine.loadedItem))
        pumpMainSlices(slices = 3) { }
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    /**
     * The end is dispatched to main first (the block posting it runs ahead of everything dispatched later); a seek away
     * from the end is then called from another thread and accepted, its main-thread block queued behind the end.
     */
    @Test
    fun anEndQueuedBeforeAnAcceptedSeekAwayFromTheEndIsNotReported() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedEngine(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        val accepted: Long = onBackgroundWhileMainIsBlocked {
            engine.seekTo(500L)
            engine.positionMs()
        }
        assertEquals(500L, accepted, "control: the seek was accepted and is the playhead the engine answers")
        assertTrue(log.outcomes.isEmpty(), "control: nothing has run on main yet")
        pumpMainSlices(slices = 10) { }
        assertEquals(
            emptyList(),
            log.outcomes,
            "an end that an already called seekTo(500) of a 2000 ms source had superseded was reported",
        )
        engine.release()
    }

    /** Seek called first (its main block runs first and the platform seek is under way), then the end arrives. */
    @Test
    fun anEndArrivingWhileAnAcceptedSeekAwayFromTheEndIsStillUnderWayIsNotReported() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedEngine(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        onBackgroundWhileMainIsBlocked { engine.seekTo(500L) }
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        assertTrue(log.outcomes.isEmpty(), "control: nothing has run on main yet")
        pumpMainSlices(slices = 10) { }
        assertEquals(
            emptyList(),
            log.outcomes,
            "an end that arrived right behind an accepted seekTo(500) away from the end was reported",
        )
        engine.release()
    }

    /** Over-fix guard: a seek that has been applied long before the end does not swallow a later, real end. */
    @Test
    fun anEndAfterAnAppliedSeekIsStillReported() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedEngine(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        engine.seekTo(500L)
        pumpMainSlices(slices = 25) { }
        assertTrue(engine.positionMs() in 480L..700L, "control: the seek was applied: ${engine.positionMs()}")
        postPlayedToEnd(item)
        pumpMainUntil("the end after an applied seek to be reported") { log.outcomes.isNotEmpty() }
        pumpMainSlices(slices = 3) { }
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    /**
     * The same attack through the shared player (the user-visible consequence): a Ready player, an end queued on main,
     * then `seekTo(500)` from another thread. The seek is the user's last action, so the player must not publish
     * Completed (its stale-completion check compares epochs stamped at report time, after the seek call returned).
     */
    @Test
    fun theSharedPlayerDoesNotPublishCompletedForAnEndQueuedBeforeItsSeek() {
        val engine: AvPlayerEngine = newEngine()
        val player: AudioPlayer = createAudioPlayer(
            engine,
            AudioPlayerConfig(positionUpdateIntervalMs = 50L),
            Dispatchers.Default,
        )
        try {
            runPumped { player.prepare(AudioSource.File(movie.path)) }
            assertTrue(player.stateFlow.value is PlayerState.Ready, "control: the player is Ready: ${player.stateFlow.value}")
            val item: AVPlayerItem = checkNotNull(engine.loadedItem)
            dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
            onBackgroundWhileMainIsBlocked { player.seekTo(500L) }
            pumpMainSlices(slices = 10) { }
            val state: PlayerState = player.stateFlow.value
            assertTrue(
                state !is PlayerState.Completed,
                "the player published $state although the user's last call was seekTo(500) away from the end",
            )
        } finally {
            player.release()
            pumpMainSlices(slices = 3) { }
        }
    }
}
