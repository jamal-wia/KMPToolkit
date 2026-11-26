package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * The engine conformance suite of PLAN 6.2 against the real [AvPlayerEngine]: a silent WAV file for loads that work,
 * a `Remote` to an unroutable address for the load that never completes, a missing file for the load that fails.
 *
 * The clauses run through [runPumped]: the test body (and its virtual-time scheduler) lives on a background thread
 * while the main thread turns the run loop the engine's main-thread steps and the item's status depend on.
 */
class AvPlayerEngineContractTest : PlaybackEngineContractTest() {

    private val fixtures: MutableList<WavFixture> = mutableListOf()

    @AfterTest
    fun deleteFixtures() {
        fixtures.forEach { it.delete() }
        fixtures.clear()
    }

    override fun runEngineTest(body: suspend TestScope.() -> Unit): TestResult =
        // Vacuous (with a printed MEDIA-UNAVAILABLE line) where the environment cannot load any media, see mediaAvailable().
        if (mediaAvailable()) runPumped { runTest(timeout = IOS_TEST_BOUND_SECONDS.seconds) { body() } } else Unit

    override fun newSubject(): Subject {
        val wav: WavFixture = WavFixture.create()
        fixtures += wav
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
                        Kind.Good -> AudioSource.File(wav.path)
                        Kind.Never -> AudioSource.Remote("http://10.255.255.1/never.m4a")
                        Kind.Fail -> AudioSource.File(wav.path + ".missing.m4a")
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
