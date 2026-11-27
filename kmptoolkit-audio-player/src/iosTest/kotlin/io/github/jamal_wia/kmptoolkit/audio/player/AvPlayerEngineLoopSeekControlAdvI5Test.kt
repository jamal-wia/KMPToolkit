package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.AVFoundation.AVPlayerItem
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * Unit I, round 5 (catalogue, attack list item 4 "seek hold"): `positionMs()` equals the target right after `seekTo` and
 * through everything taken before the main-thread seek runs. Here the thing taken first is the looping restart of an end
 * that was already queued on main. Sentence: `PlaybackEngine.seekTo` "Moves the playhead" with the seek hold of PLAN 5.5
 * ("positionMs() is the target at once"), and docs 05 (iOS) "A `seekTo` is remembered as the playhead at once, so a position
 * read right after it never shows the old one".
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineLoopSeekControlAdvI5Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create(durationMs = 4_000)
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private fun <T> onBackgroundWhileMainIsBlocked(block: () -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val result: Deferred<T> = scope.async { block() }
            return runBlocking { withTimeout(5_000L) { result.await() } }
        } finally {
            scope.cancel()
        }
    }

    /** Control and settling: the same sequence ends with the playhead at the accepted target (the later call wins). */
    @Test
    fun theSameSequenceSettlesAtTheAcceptedTarget() {
        val engine: AvPlayerEngine = newEngine()
        engine.setLooping(true)
        runPumped { engine.load(AudioSource.File(movie.path)) }
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackgroundWhileMainIsBlocked { engine.seekTo(3_000L) }
        pumpMainSlices(slices = 30) { }
        val settled: Long = engine.positionMs()
        assertTrue(settled in 2_950L..3_400L, "the playhead did not settle at the accepted seek target: $settled")
        engine.release()
    }
}
