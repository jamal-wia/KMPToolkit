package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusUnknown

/**
 * Breaker review, round 3, group grp-d (ticket 7.0.0, iOS audio engine). Attacks the D-4 fix: every status read made
 * while a session is still loading must have a thrower behind it. Here the read comes from neither the load's poll
 * nor its last refresh but from a transport call's refresh (`start()` during the load), the third reader of the
 * status. `PlaybackEngineListener.onFailed`: never while `load` is still running; the load throws the failure instead.
 */
class AvPlayerEngineBreakerR3Test {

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
    fun aFailedStatusReadByATransportCallDuringTheLoadIsThrownByTheLoadAndNeverReported() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val failed = AtomicInt(0)
        val failedReads = AtomicInt(0)
        engine.itemStatusOf = { _: AVPlayerItem ->
            if (failed.value == 1) {
                failedReads.addAndGet(1)
                AVPlayerItemStatusFailed
            } else {
                AVPlayerItemStatusUnknown // the load stays in flight
            }
        }
        val loading: Deferred<Result<Unit>> = async { runCatching { engine.load(AudioSource.File(movie.path)) } }
        awaitCondition("the load to hold its session") { engine.hasPlayer }

        failed.value = 1
        engine.start() // its main-thread refresh reads the status while the session is still loading
        engine.pause()
        val outcome: Result<Unit> = loading.await()
        awaitMonitorIntervals(movie.path)

        assertTrue(failedReads.value >= 1, "control: a Failed status was read")
        assertTrue(outcome.isFailure, "a failure read during the load must be thrown by load()")
        assertEquals(emptyList(), log.all, "the listener heard about a failure while or after the load threw it")
        assertFalse(engine.hasPlayer, "the failed load left its session behind")
    }
}
