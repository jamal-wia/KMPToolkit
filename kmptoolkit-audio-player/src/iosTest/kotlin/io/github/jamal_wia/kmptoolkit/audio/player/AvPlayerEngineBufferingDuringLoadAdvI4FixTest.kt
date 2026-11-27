package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit I, round 4 fix (r4-S2, rejected as a defect, pinned as the contract): `PlaybackEngineListener.onBufferingChanged`
 * says a stall reported while the source is still loading is held by the player and published when the load settles, so
 * the engine reports a stall of a loading source; what it never reports for a source `load` has not returned is a
 * completion or a failure (`onCompleted`, `onFailed`: "An engine must not call it while load is still running").
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineBufferingDuringLoadAdvI4FixTest {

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
    fun aStallOfALoadingSourceIsReportedButNeitherACompletionNorAFailureIs() {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val stalled = AtomicInt(1)
        engine.stalledOf = { _ -> stalled.value == 1 }
        val rig = DoneWindowRig(engine, movie.path)
        try {
            rig.runLoadToTheDoneWindow()
            postPlayedToEnd(checkNotNull(engine.loadedItem))
            postFailure(checkNotNull(engine.loadedItem), "adv.i4.buffering", 7)
            pumpMainSlices(slices = 5) { }
            assertEquals(listOf("buffering:true"), log.all, "the stall is reported once; no completion, no failure before load returned")

            rig.dispatcher.drain()
            assertTrue(checkNotNull(rig.outcome.value).isFailure, "the failure that arrived in the window is thrown by load")
            assertEquals(listOf("buffering:true"), log.all, "nothing more was reported for the source load threw")
        } finally {
            rig.finish()
        }
    }
}
