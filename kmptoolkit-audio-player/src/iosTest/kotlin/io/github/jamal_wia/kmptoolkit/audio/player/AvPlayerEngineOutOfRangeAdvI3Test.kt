package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Unit I, round 3 (contract-lawyer): values outside what the player hands down. `PlaybackEngine.setVolume` "Must not throw"
 * and `setSpeed` "Must not throw: a rate the platform refuses is ignored and playback keeps its previous rate" do not carve
 * out values the player never sends, so a custom host driving the engine directly must not crash it either. Getters
 * "return 0 when unknown, never a negative or NaN-derived value".
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineOutOfRangeAdvI3Test {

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
    fun volumesOutsideZeroToOneAreSurvived() = runPumpedLong {
        val engine: AvPlayerEngine = newEngine()
        engine.load(AudioSource.File(movie.path))
        engine.start()
        listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -1f, 2f, Float.MAX_VALUE, -Float.MAX_VALUE, 0.5f)
            .forEach { volume: Float ->
                engine.setVolume(volume)
                withContext(Dispatchers.Main) { }
                assertTrue(engine.positionMs() >= 0L, "position after volume $volume")
            }
        engine.pause()
        engine.release()
    }

    @Test
    fun speedsOutsideTheFinitePositiveRangeAreSurvived() = runPumpedLong {
        val engine: AvPlayerEngine = newEngine()
        engine.load(AudioSource.File(movie.path))
        listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -1f, 0f, -Float.MIN_VALUE, 1f).forEach { speed: Float ->
            engine.start()
            engine.setSpeed(speed)
            engine.seekTo(50L)
            engine.pause()
            engine.setSpeed(speed)
            withContext(Dispatchers.Main) { }
            assertTrue(engine.positionMs() >= 0L, "position after speed $speed")
            assertTrue(engine.durationMs() >= 0L, "duration after speed $speed")
        }
        assertEquals(true, engine.hasPlayer)
        engine.release()
    }
}
