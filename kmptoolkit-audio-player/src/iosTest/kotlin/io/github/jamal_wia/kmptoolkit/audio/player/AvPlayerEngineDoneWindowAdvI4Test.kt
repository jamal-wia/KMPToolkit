package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit I, round 4 (translation-equivalence): the window between the load's main-thread body finishing and the caller of
 * `load` resuming. In 7.0.0 the caller only awaits the body, so the caller's dispatcher decides how long the window is:
 * [ManualDispatcher] holds the caller's resumption until the test drains it. These are the controls and the cancellation
 * side of that window (the release side is the round's suspect r4-S1).
 *
 * Contract sentences: `PlaybackEngine` "[load] honors cancellation ... Cancelled, it leaves nothing loaded" and "[load]
 * after [release] must work"; docs 05-platform-notes (iOS) "a cancelled `load` never leaves the engine loaded".
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineDoneWindowAdvI4Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    @Test
    fun aCancellationInTheSameWindowLeavesNothingLoadedAndTearsDownOnce() {
        val rig = DoneWindowRig(newEngine(), movie.path)
        try {
            rig.runLoadToTheDoneWindow()

            rig.load.cancel()
            rig.dispatcher.drain()
            val result: Result<Unit> = checkNotNull(rig.outcome.value) { "the cancelled load never returned" }
            assertTrue(result.isFailure, "a cancelled load does not succeed")
            assertFalse(rig.engine.hasPlayer, "a cancelled load leaves nothing loaded the moment it returns")
            pumpMainSlices(slices = 3) { }
            assertEquals(1, rig.tearDowns.value, "the session of the cancelled load is torn down exactly once")
        } finally {
            rig.finish()
        }
    }

    @Test
    fun theControlWithoutAnyInterferenceReturnsNormallyWithTheSessionLoaded() {
        val rig = DoneWindowRig(newEngine(), movie.path)
        try {
            rig.runLoadToTheDoneWindow()
            rig.dispatcher.drain()
            val result: Result<Unit> = checkNotNull(rig.outcome.value) { "the load never returned" }
            assertTrue(result.isSuccess, "control: nobody interfered, so the load succeeds")
            assertTrue(rig.engine.hasPlayer)
            assertEquals(0, rig.tearDowns.value)
        } finally {
            rig.finish()
        }
    }

    @Test
    fun aLoadAfterACancellationInTheWindowWorksAndTheOldTeardownNeverTouchesIt() {
        val rig = DoneWindowRig(newEngine(), movie.path)
        try {
            rig.runLoadToTheDoneWindow()
            rig.load.cancel()
            rig.dispatcher.drain()
            assertFalse(rig.engine.hasPlayer, "control: the cancelled load left nothing")

            runPumped { rig.engine.load(AudioSource.File(movie.path)) }
            pumpMainSlices(slices = 5) { }
            assertTrue(rig.engine.hasPlayer, "the new load's session survived the old session's queued teardown")
            assertEquals(1, rig.tearDowns.value, "only the cancelled load's session was torn down so far")
            rig.engine.release()
            pumpMainSlices(slices = 3) { }
            assertEquals(2, rig.tearDowns.value, "the release tears the new session down (control that the counter counts)")
        } finally {
            rig.finish()
        }
    }
}
