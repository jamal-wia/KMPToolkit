package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import platform.AVFoundation.AVPlayerItem

/**
 * Unit I, round 5 (catalogue + concurrency-storm): a seek the engine accepted supersedes an end that is still queued.
 * Sentence (`PlaybackEngine`, "A completion describes the playhead when it was reported"): "an engine that hands its
 * calls or its events to another thread must not report an end that a [seekTo] away from the end, already called,
 * has superseded (even if that seek has not been applied yet)". The iOS engine hands every end to the main queue, and
 * its seekTo applies on main later, so an end queued on main before a seek from another thread must not be reported.
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineSupersededEndControlsAdvI5Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create(durationMs = 2_000)
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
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
}
