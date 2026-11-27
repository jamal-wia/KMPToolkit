package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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

    private lateinit var movie: SilentMovieFixture
    private lateinit var shortMovie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
        shortMovie = SilentMovieFixture.create(durationMs = 500)
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
        shortMovie.delete()
    }

    private suspend fun AvPlayerEngine.itemOnMain(): AVPlayerItem =
        withContext(Dispatchers.Main) { checkNotNull(loadedItem) { "no item loaded" } }

    private suspend fun AvPlayerEngine.playerOnMain(): AVPlayer =
        withContext(Dispatchers.Main) { checkNotNull(loadedPlayer) { "no player loaded" } }

    @Test
    fun theEndOfALoopingSourceRestartsAtZeroAtTheRememberedSpeedAndReportsNothing() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.setLooping(true)
        engine.setSpeed(1.5f)
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = engine.itemOnMain()
        engine.start() // the realistic case: only a source the app is playing restarts
        engine.seekTo(1_500L)
        assertEquals(1_500L, engine.positionMs())
        awaitCondition("the seek to finish") { !engine.hasPendingSeek }

        postPlayedToEnd(item)
        awaitCondition("the restart to 0") { engine.positionMs() < 1_000L }

        assertEquals(emptyList(), log.outcomes, "a looping end must not complete the player")
        val rate: Float = withContext(Dispatchers.Main) { engine.playerOnMain().rate }
        assertEquals(1.5f, rate, "the remembered speed is applied again after the restart")
        engine.release()
    }

    @Test
    fun turningLoopingOffMakesTheNextEndComplete() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.setLooping(true)
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = engine.itemOnMain()
        engine.seekTo(1_500L)
        // The seek is over before the end arrives: an end behind a seek still under way is superseded (PlaybackEngine).
        awaitCondition("the seek to finish") { !engine.hasPendingSeek }

        postPlayedToEnd(item)
        awaitCondition("the restart to 0") { engine.positionMs() < 1_000L }
        engine.setLooping(false)
        postPlayedToEnd(item)
        awaitCondition("the completion") { log.outcomes.isNotEmpty() }

        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    @Test
    fun theVolumeAskedForBeforeALoadIsAppliedByTheLoad() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        engine.setVolume(0.25f)
        engine.load(AudioSource.File(movie.path))

        val volume: Float = withContext(Dispatchers.Main) { engine.playerOnMain().volume }

        assertEquals(0.25f, volume)
        engine.release()
    }

    @Test
    fun aVolumeSetWhileLoadedReachesThePlayerOnMainAndSurvivesTheNextLoad() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        engine.load(AudioSource.File(movie.path))
        engine.setVolume(0.5f)
        awaitCondition("the volume on the player") {
            // AVPlayer is read on the main thread only, so the Default-thread poll hops there for one read.
            runBlocking(Dispatchers.Main) { engine.loadedPlayer?.volume == 0.5f }
        }

        engine.load(AudioSource.File(movie.path))
        val volume: Float = withContext(Dispatchers.Main) { engine.playerOnMain().volume }

        assertTrue(volume == 0.5f, "the second load must start at the last volume, got $volume")
        engine.release()
    }

    @Test
    fun aLoopingSourceWrapsAtTwoRealEndsWithoutCompletingAndTheNextRealEndCompletesOnceLoopingIsOff() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.setLooping(true)
        engine.load(AudioSource.File(shortMovie.path))
        engine.start()

        // A wrap: the playhead was past the high mark, then fell back below the low mark.
        var high = false
        var wraps = 0
        awaitCondition("two wraps of the playhead over real ends") {
            val position: Long = engine.positionMs()
            if (position > WRAP_HIGH_MS) {
                high = true
            } else if (high && position < WRAP_LOW_MS) {
                wraps++
                high = false
            }
            wraps >= 2
        }
        assertEquals(emptyList(), log.outcomes, "a looping end must not complete the player")

        engine.setLooping(false)
        awaitCondition("the completion at the next real end") { "completed" in log.outcomes }
        repeat(5) { withContext(Dispatchers.Main) { } }
        assertEquals(listOf("completed"), log.outcomes, "exactly one completion, and no failure")
        engine.release()
    }

    private companion object {
        const val WRAP_HIGH_MS: Long = 300L
        const val WRAP_LOW_MS: Long = 150L
    }
}
