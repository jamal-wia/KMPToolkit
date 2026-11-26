package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.rate
import platform.AVFoundation.volume

/**
 * Looping (PLAN 4, 5.5: the end of a looping source restarts at 0 at the remembered speed and reports nothing) and the
 * volume that outlives every load. The end of the item is posted by the test, and the order of notifications is the
 * proof: a later marker that arrives means the earlier one was handled.
 */
class AvPlayerEngineLoopingAndVolumeTest {

    private lateinit var wav: WavFixture

    @BeforeTest
    fun setUp() {
        wav = WavFixture.create()
    }

    @AfterTest
    fun tearDown() {
        wav.delete()
    }

    private suspend fun AvPlayerEngine.itemOnMain(): AVPlayerItem =
        withContext(Dispatchers.Main) { checkNotNull(loadedItem) { "no item loaded" } }

    private suspend fun AvPlayerEngine.playerOnMain(): AVPlayer =
        withContext(Dispatchers.Main) { checkNotNull(loadedPlayer) { "no player loaded" } }

    @Test
    fun theEndOfALoopingSourceRestartsAtZeroAtTheRememberedSpeedAndReportsNothing() = runPumpedWithMedia {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.setLooping(true)
        engine.setSpeed(1.5f)
        engine.load(AudioSource.File(wav.path))
        val item: AVPlayerItem = engine.itemOnMain()
        engine.seekTo(1_500L)
        assertEquals(1_500L, engine.positionMs())

        postPlayedToEnd(item)
        awaitCondition("the restart to 0") { engine.positionMs() < 1_000L }

        assertEquals(emptyList(), log.outcomes, "a looping end must not complete the player")
        val rate: Float = withContext(Dispatchers.Main) { engine.playerOnMain().rate }
        assertEquals(1.5f, rate, "the remembered speed is applied again after the restart")
        engine.release()
    }

    @Test
    fun turningLoopingOffMakesTheNextEndComplete() = runPumpedWithMedia {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.setLooping(true)
        engine.load(AudioSource.File(wav.path))
        val item: AVPlayerItem = engine.itemOnMain()
        engine.seekTo(1_500L)

        postPlayedToEnd(item)
        awaitCondition("the restart to 0") { engine.positionMs() < 1_000L }
        engine.setLooping(false)
        postPlayedToEnd(item)
        awaitCondition("the completion") { log.outcomes.isNotEmpty() }

        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    @Test
    fun theVolumeAskedForBeforeALoadIsAppliedByTheLoad() = runPumpedWithMedia {
        val engine: AvPlayerEngine = newEngine()
        engine.setVolume(0.25f)
        engine.load(AudioSource.File(wav.path))

        val volume: Float = withContext(Dispatchers.Main) { engine.playerOnMain().volume }

        assertEquals(0.25f, volume)
        engine.release()
    }

    @Test
    fun aVolumeSetWhileLoadedReachesThePlayerOnMainAndSurvivesTheNextLoad() = runPumpedWithMedia {
        val engine: AvPlayerEngine = newEngine()
        engine.load(AudioSource.File(wav.path))
        engine.setVolume(0.5f)
        awaitCondition("the volume on the player") {
            // Read on main through the dispatcher; the check itself is quick.
            engine.loadedPlayer?.volume == 0.5f
        }

        engine.load(AudioSource.File(wav.path))
        val volume: Float = withContext(Dispatchers.Main) { engine.playerOnMain().volume }

        assertTrue(volume == 0.5f, "the second load must start at the last volume, got $volume")
        engine.release()
    }
}
