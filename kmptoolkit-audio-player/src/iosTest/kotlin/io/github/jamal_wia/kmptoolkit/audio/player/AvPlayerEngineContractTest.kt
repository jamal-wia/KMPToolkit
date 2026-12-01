package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * The engine conformance suite of PLAN 6.2 against the real [AvPlayerEngine]: a generated silent video-only movie for loads that work,
 * a `Remote` to an unroutable address for the load that never completes, a missing file for the load that fails.
 *
 * The clauses run through [runPumped]: the test body (and its virtual-time scheduler) lives on a background thread
 * while the main thread turns the run loop the engine's main-thread steps and the item's status depend on.
 */
class AvPlayerEngineContractTest : PlaybackEngineContractTest() {

    private lateinit var movie: SilentMovieFixture

    // Created on the main (test) thread: the clauses run on a background thread, and writing the movie pumps the run loop.
    @BeforeTest
    fun createFixture() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun deleteFixture() {
        movie.delete()
    }

    /** The canary: if the environment ever loses even video, this fails loudly instead of anything going vacuous. */
    @Test
    fun theMovieFixtureLoadsReadyThroughTheEngine() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        engine.load(AudioSource.File(movie.path))
        val duration: Long = engine.durationMs()
        engine.release()
        assertTrue(
            kotlin.math.abs(duration - movie.durationMs) <= SilentMovieFixture.FRAME_MS,
            "the fixture of ${movie.durationMs} ms loaded with a length of $duration ms",
        )
    }

    override fun runEngineTest(body: suspend TestScope.() -> Unit): TestResult =
        runPumped { runTest(timeout = IOS_TEST_BOUND_SECONDS.seconds) { body() } }

    override fun newSubject(): Subject {
        val avEngine: AvPlayerEngine = newEngine()
        return object : Subject {
            private var next: Kind = Kind.Good

            override val engine: PlaybackEngine = avEngine

            /** The source of the next load; a never-completing or failing kind is used once, then it is the file again. */
            override val source: AudioSource
                get() {
                    val kind: Kind = next
                    next = Kind.Good
                    return when (kind) {
                        Kind.Good -> AudioSource.File(movie.path)
                        Kind.Never -> AudioSource.Remote("http://10.255.255.1/never.m4a")
                        Kind.Fail -> AudioSource.File(movie.path + ".missing.m4a")
                    }
                }

            override fun neverCompleteNextLoad() {
                next = Kind.Never
            }

            override fun failNextLoad() {
                next = Kind.Fail
            }
        }
    }

    override fun assertNothingLoaded(subject: Subject) {
        val avEngine: AvPlayerEngine = subject.engine as AvPlayerEngine
        assertFalse(avEngine.hasPlayer, "the abandoned load left its player behind")
        assertEquals(0L, avEngine.positionMs(), "the playhead survived the abandoned load")
        assertEquals(0L, avEngine.durationMs(), "the length survived the abandoned load")
    }

    private enum class Kind { Good, Never, Fail }
}
