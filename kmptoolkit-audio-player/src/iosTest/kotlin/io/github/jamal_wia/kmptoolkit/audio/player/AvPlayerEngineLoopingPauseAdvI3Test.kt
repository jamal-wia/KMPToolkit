package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.rate

/**
 * Unit I, round 3 (mutant M12): the end of a looping source restarts it only while the app is playing; "a pause that
 * ran before this notification stays a pause" (AvPlayerEngine.onPlayedToEnd). Control: the same end without the pause
 * restarts at the remembered speed.
 */
class AvPlayerEngineLoopingPauseAdvI3Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private suspend fun rateOf(engine: AvPlayerEngine): Float = withContext(Dispatchers.Main) { checkNotNull(engine.loadedPlayer).rate }

    private suspend fun drainMain() {
        repeat(5) { withContext(Dispatchers.Main) { } }
    }

    @Test
    fun aPausedLoopingSourceStaysPausedAtItsEnd() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.setLooping(true)
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = withContext(Dispatchers.Main) { checkNotNull(engine.loadedItem) }
        engine.start()
        engine.pause()
        drainMain()

        postPlayedToEnd(item)
        drainMain()

        assertEquals(0f, rateOf(engine), "a paused looping source must not restart at its end")
        assertEquals(emptyList(), log.outcomes, "a looping end reports nothing")
        engine.release()
    }

    @Test
    fun aPlayingLoopingSourceRestartsAtItsEndControl() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        engine.setLooping(true)
        engine.setSpeed(1.5f)
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = withContext(Dispatchers.Main) { checkNotNull(engine.loadedItem) }
        engine.start()
        drainMain()

        postPlayedToEnd(item)
        drainMain()

        assertEquals(1.5f, rateOf(engine), "control: a playing looping source restarts at the remembered speed")
        engine.release()
    }
}
