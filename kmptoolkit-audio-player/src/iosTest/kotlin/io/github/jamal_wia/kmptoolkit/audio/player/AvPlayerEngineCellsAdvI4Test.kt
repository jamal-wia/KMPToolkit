package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.rate
import platform.AVFoundation.setRate
import platform.AVFoundation.setVolume
import platform.AVFoundation.volume

/**
 * Unit I, round 4 (translation-equivalence of the cell rows): a value that equals the one already in a cell must still
 * reach the player, because the AVPlayer can have been changed behind the engine's back; the listener the cells hold is
 * never asked `equals` or `hashCode` (before 7.0.0 a plain field was only assigned); the seek ceiling holds in the value
 * the getter answers. Sentences: `PlaybackEngine` "[setVolume] and [setLooping] apply to the loaded source and to every
 * later one until changed"; docs 05 "`setListener` replaces the previous listener even when the new one is `equals` to
 * it, and never calls the listener's `equals` or `hashCode`"; docs 05 "The iOS engine saturates to the same ceiling";
 * `PlaybackEngine.seekTo` "never above `Long.MAX_VALUE / 1_000_000`".
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineCellsAdvI4Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private fun AvPlayerEngine.mainPlayer(): AVPlayer = checkNotNull(loadedPlayer) { "no player loaded" }

    private fun loadOnMain(engine: AvPlayerEngine) {
        runPumped { engine.load(AudioSource.File(movie.path)) }
    }

    @Test
    fun anEqualVolumeWrittenAgainStillReachesAPlayerChangedBehindTheEnginesBack() {
        val engine: AvPlayerEngine = newEngine()
        engine.setVolume(0.5f)
        pumpMainSlices(slices = 2) { }
        loadOnMain(engine)
        val player: AVPlayer = engine.mainPlayer()
        assertEquals(0.5f, player.volume, "control: the load applied the remembered volume")

        player.volume = 0.1f
        assertEquals(0.1f, player.volume, "control: the tamper took effect")
        engine.setVolume(0.5f)
        pumpMainSlices(slices = 2) { }
        assertEquals(0.5f, player.volume, "an equal volume was dropped instead of applied")

        player.volume = 0.1f
        engine.setVolume(0.5f)
        pumpMainSlices(slices = 2) { }
        assertEquals(0.5f, player.volume, "the same again, a third write of one value")
        engine.release()
        pumpMainSlices(slices = 2) { }
    }

    @Test
    fun anEqualVolumeIsAppliedToTheNextLoadToo() {
        val engine: AvPlayerEngine = newEngine()
        engine.setVolume(0.3f)
        pumpMainSlices(slices = 2) { }
        engine.setVolume(0.3f)
        loadOnMain(engine)
        assertEquals(0.3f, engine.mainPlayer().volume, "first load")
        engine.release()
        pumpMainSlices(slices = 2) { }
        loadOnMain(engine)
        assertEquals(0.3f, engine.mainPlayer().volume, "a later load applies the remembered volume again")
        engine.release()
        pumpMainSlices(slices = 2) { }
    }

    @Test
    fun anEqualSpeedWrittenAgainWhilePlayingStillReachesAPlayerChangedBehindTheEnginesBack() {
        val engine: AvPlayerEngine = newEngine()
        loadOnMain(engine)
        val player: AVPlayer = engine.mainPlayer()
        engine.setSpeed(2f)
        pumpMainSlices(slices = 2) { }
        assertEquals(0f, player.rate, "control: a paused player is not resumed by a speed change")
        engine.start()
        pumpMainSlices(slices = 2) { }
        assertEquals(2f, player.rate, "control: start applies the remembered speed")

        player.rate = 1f
        assertEquals(1f, player.rate, "control: the tamper took effect")
        engine.setSpeed(2f)
        pumpMainSlices(slices = 2) { }
        assertEquals(2f, player.rate, "an equal speed was dropped instead of applied to a moving player")
        engine.pause()
        pumpMainSlices(slices = 2) { }
        engine.release()
        pumpMainSlices(slices = 2) { }
    }

    @Test
    fun theSpeedChosenWithNothingLoadedHoldsFromTheFirstPlayOfEveryLaterSource() {
        val engine: AvPlayerEngine = newEngine()
        engine.setSpeed(1.5f)
        pumpMainSlices(slices = 2) { }
        repeat(2) { round: Int ->
            loadOnMain(engine)
            engine.start()
            pumpMainSlices(slices = 2) { }
            assertEquals(1.5f, engine.mainPlayer().rate, "round $round: the speed set before any load applies on the first start")
            engine.pause()
            pumpMainSlices(slices = 2) { }
            engine.release()
            pumpMainSlices(slices = 2) { }
        }
    }

    /** A listener whose `equals`, `hashCode` and `toString` must never be called. */
    private class ForbiddenIdentity(private val completions: AtomicInt) : PlaybackEngineListener {
        override fun onCompleted() {
            completions.addAndGet(1)
        }

        override fun onFailed(cause: Throwable) = Unit

        override fun onBufferingChanged(isBuffering: Boolean) = Unit

        override fun equals(other: Any?): Boolean = throw AssertionError("the engine called equals on a listener")

        override fun hashCode(): Int = throw AssertionError("the engine called hashCode on a listener")

        override fun toString(): String = throw AssertionError("the engine called toString on a listener")
    }

    @Test
    fun theEngineNeverAsksAListenerForItsEqualsOrHashCode() {
        val engine: AvPlayerEngine = newEngine()
        val firstCompletions = AtomicInt(0)
        val secondCompletions = AtomicInt(0)
        engine.setListener(ForbiddenIdentity(firstCompletions))
        engine.setListener(ForbiddenIdentity(secondCompletions))
        loadOnMain(engine)
        val item = assertNotNull(engine.loadedItem)

        postPlayedToEnd(item)
        pumpMainUntil("the completion") { secondCompletions.value > 0 }
        pumpMainSlices(slices = 3) { }
        assertEquals(1, secondCompletions.value, "the newest listener hears the completion once")
        assertEquals(0, firstCompletions.value, "the replaced listener hears nothing")

        engine.setListener(null)
        engine.setListener(ForbiddenIdentity(firstCompletions))
        postPlayedToEnd(item)
        pumpMainUntil("the second completion") { firstCompletions.value > 0 }
        assertEquals(1, firstCompletions.value)
        engine.release()
        pumpMainSlices(slices = 2) { }
    }

    @Test
    fun aSeekToTheLargestPositionTheContractAllowsReadsBackAsTheSaturatedCeilingNotTheRawValue() {
        val engine: AvPlayerEngine = newEngine()
        loadOnMain(engine)
        val ceiling: Long = Int.MAX_VALUE.toLong()
        for (target: Long in listOf(Long.MAX_VALUE / 1_000_000L, ceiling + 1L, ceiling)) {
            engine.seekTo(target)
            assertEquals(ceiling, engine.positionMs(), "seek to $target: the position held for the pending seek is the ceiling")
        }
        engine.seekTo(-5L)
        assertEquals(0L, engine.positionMs(), "a negative target is held as 0")
        assertFalse(engine.positionMs() < 0L)
        engine.release()
        pumpMainSlices(slices = 2) { }
        assertTrue(engine.positionMs() == 0L && engine.durationMs() == 0L, "released: both getters answer 0")
    }
}
