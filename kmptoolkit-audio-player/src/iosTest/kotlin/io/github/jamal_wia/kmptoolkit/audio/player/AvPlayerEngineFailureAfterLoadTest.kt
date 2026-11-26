package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay

/**
 * D1 (PLAN 5.5, 6.3): a failure that arrives after a successful load is reported once, for the current session only.
 * The failure notification is posted by the test onto the real item; the order of notifications is the proof: a later
 * marker that arrives means every earlier one has been handled.
 */
class AvPlayerEngineFailureAfterLoadTest {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private suspend fun AvPlayerEngine.loadedItemOnMain(): AVPlayerItem =
        withContext(Dispatchers.Main) { checkNotNull(loadedItem) { "no item loaded" } }

    @Test
    fun aPostedFailureReportsOnFailedExactlyOnce() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = engine.loadedItemOnMain()

        postFailure(item, "GrpDTest", 42L)
        postFailure(item, "GrpDTest", 43L)
        postPlayedToEnd(item) // the marker: it comes after both failures
        awaitCondition("the marker completion") { "completed" in log.outcomes }

        val outcomes: List<String> = log.outcomes
        assertEquals(2, outcomes.size, outcomes.toString())
        assertTrue(outcomes[0].startsWith("failed:AVPlayerItem failed (GrpDTest 42)"), outcomes[0])
        assertEquals("completed", outcomes[1])
        engine.release()
    }

    @Test
    fun aFailureWithoutAnErrorIsReportedAsUnknown() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))

        postFailureWithoutError(engine.loadedItemOnMain())
        awaitCondition("the failure") { log.outcomes.isNotEmpty() }

        assertEquals(listOf("failed:AVPlayerItem failed: unknown error"), log.outcomes)
        engine.release()
    }

    @Test
    fun aFailureOfADroppedSessionIsNotReported() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val dropped: AVPlayerItem = engine.loadedItemOnMain()
        engine.release()
        postFailure(dropped, "GrpDTest", 1L)

        engine.load(AudioSource.File(movie.path))
        postFailure(engine.loadedItemOnMain(), "GrpDTest", 2L) // the marker of the current session
        awaitCondition("the current session's failure") { log.outcomes.isNotEmpty() }

        val outcomes: List<String> = log.outcomes
        assertEquals(1, outcomes.size, outcomes.toString())
        assertTrue(outcomes[0].startsWith("failed:AVPlayerItem failed (GrpDTest 2)"), outcomes[0])
        engine.release()
    }

    @Test
    fun aFailureAfterReleaseIsNotReported() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = engine.loadedItemOnMain()
        engine.release()

        postFailure(item, "GrpDTest", 5L)
        // The marker: a second engine's own failure arrives after the dropped one was delivered.
        val other: AvPlayerEngine = newEngine()
        val otherLog = EventLog()
        other.setListener(otherLog)
        other.load(AudioSource.File(movie.path))
        postFailure(other.loadedItemOnMain(), "GrpDTest", 6L)
        awaitCondition("the marker failure") { otherLog.outcomes.isNotEmpty() }

        assertEquals(emptyList(), log.outcomes)
        other.release()
    }

    /** Lets everything the engine queued on the main queue before this call run (the main queue is FIFO). */
    private suspend fun drainMain(rounds: Int = 5) {
        repeat(rounds) { withContext(Dispatchers.Main) { } }
    }

    @Test
    fun aLateFailedStatusIsReportedOnceAcrossBothPaths() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = engine.loadedItemOnMain()

        engine.itemStatusOf = { AVPlayerItemStatusFailed } // what the monitor reads on its next tick
        awaitCondition("the monitor's failure") { log.outcomes.any { it.startsWith("failed:") } }
        postFailure(item, "GrpDTest", 77L) // the second path, same session
        postPlayedToEnd(item) // the marker: it comes after the posted failure

        awaitCondition("the marker completion") { "completed" in log.outcomes }
        val failures: List<String> = log.outcomes.filter { it.startsWith("failed:") }
        assertEquals(1, failures.size, "failure reported more than once: ${log.outcomes}")
        engine.release()
    }

    @Test
    fun aLateFailedStatusAfterReleaseIsNotReported() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val consulted = AtomicInt(0)
        val fail = AtomicInt(0)
        engine.itemStatusOf = { _: AVPlayerItem ->
            consulted.addAndGet(1)
            if (fail.value == 1) AVPlayerItemStatusFailed else AVPlayerItemStatusReadyToPlay
        }
        awaitCondition("the monitor consulting the hook") { consulted.value > 0 } // control: the hook is live

        engine.release()
        drainMain()
        val afterTeardown: Int = consulted.value
        fail.value = 1
        awaitMonitorIntervals(movie.path) // five real monitor intervals, longer than any tick the released session could still make

        assertEquals(afterTeardown, consulted.value, "the dropped session's monitor still read the status")
        assertEquals(emptyList(), log.all)
    }

    @Test
    fun aLateFailedStatusOfAReplacedSessionIsNotReported() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val replaced: AVPlayerItem = engine.loadedItemOnMain()
        val consulted = AtomicInt(0)
        val fail = AtomicInt(0)
        engine.itemStatusOf = { item: AVPlayerItem ->
            consulted.addAndGet(1)
            if (item === replaced && fail.value == 1) AVPlayerItemStatusFailed else AVPlayerItemStatusReadyToPlay
        }

        engine.load(AudioSource.File(movie.path))
        val before: Int = consulted.value
        awaitCondition("the new session's monitor consulting the hook") { consulted.value > before + 2 } // control
        fail.value = 1 // only the replaced item would now read as failed
        val atSwitch: Int = consulted.value
        awaitCondition("more ticks after the switch") { consulted.value > atSwitch + 2 }

        assertEquals(emptyList(), log.all, "the replaced session's late failure reached the listener")
        engine.release()
    }
}
