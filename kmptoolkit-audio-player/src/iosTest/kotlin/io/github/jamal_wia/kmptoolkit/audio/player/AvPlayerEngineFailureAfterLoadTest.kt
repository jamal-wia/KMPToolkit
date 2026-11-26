package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayerItem

/**
 * D1 (PLAN 5.5, 6.3): a failure that arrives after a successful load is reported once, for the current session only.
 * The failure notification is posted by the test onto the real item; the order of notifications is the proof: a later
 * marker that arrives means every earlier one has been handled.
 */
class AvPlayerEngineFailureAfterLoadTest {

    private lateinit var wav: WavFixture

    @BeforeTest
    fun setUp() {
        wav = WavFixture.create()
    }

    @AfterTest
    fun tearDown() {
        wav.delete()
    }

    private suspend fun AvPlayerEngine.loadedItemOnMain(): AVPlayerItem =
        withContext(Dispatchers.Main) { checkNotNull(loadedItem) { "no item loaded" } }

    @Test
    fun aPostedFailureReportsOnFailedExactlyOnce() = runPumpedWithMedia {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(wav.path))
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
    fun aFailureWithoutAnErrorIsReportedAsUnknown() = runPumpedWithMedia {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(wav.path))

        postFailureWithoutError(engine.loadedItemOnMain())
        awaitCondition("the failure") { log.outcomes.isNotEmpty() }

        assertEquals(listOf("failed:AVPlayerItem failed: unknown error"), log.outcomes)
        engine.release()
    }

    @Test
    fun aFailureOfADroppedSessionIsNotReported() = runPumpedWithMedia {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(wav.path))
        val dropped: AVPlayerItem = engine.loadedItemOnMain()
        engine.release()
        postFailure(dropped, "GrpDTest", 1L)

        engine.load(AudioSource.File(wav.path))
        postFailure(engine.loadedItemOnMain(), "GrpDTest", 2L) // the marker of the current session
        awaitCondition("the current session's failure") { log.outcomes.isNotEmpty() }

        val outcomes: List<String> = log.outcomes
        assertEquals(1, outcomes.size, outcomes.toString())
        assertTrue(outcomes[0].startsWith("failed:AVPlayerItem failed (GrpDTest 2)"), outcomes[0])
        engine.release()
    }

    @Test
    fun aFailureAfterReleaseIsNotReported() = runPumpedWithMedia {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(wav.path))
        val item: AVPlayerItem = engine.loadedItemOnMain()
        engine.release()

        postFailure(item, "GrpDTest", 5L)
        // The marker: a second engine's own failure arrives after the dropped one was delivered.
        val other: AvPlayerEngine = newEngine()
        val otherLog = EventLog()
        other.setListener(otherLog)
        other.load(AudioSource.File(wav.path))
        postFailure(other.loadedItemOnMain(), "GrpDTest", 6L)
        awaitCondition("the marker failure") { otherLog.outcomes.isNotEmpty() }

        assertEquals(emptyList(), log.outcomes)
        other.release()
    }
}
