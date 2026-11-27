// r5-S2 (breaker adv-i-r5). Copy into kmptoolkit-audio-player/src/iosTest/kotlin/io/github/jamal_wia/kmptoolkit/audio/player/ and run:
// cd WT/adv-i-r5 && ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-audio-player:iosSimulatorArm64Test --rerun \
//   --tests 'io.github.jamal_wia.kmptoolkit.audio.player.AvPlayerEngineSuspectsAdvI5S2Test'
// Red (deterministic): the probe after the looping restart reads 0, not the accepted 3000. The settling control is committed in AvPlayerEngineLoopSeekControlAdvI5Test.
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
class AvPlayerEngineSuspectsAdvI5S2Test {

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

    @Test
    fun aLoopingRestartQueuedBeforeAnAcceptedSeekDoesNotPutTheOldPlayheadBackInFrontOfTheTarget() {
        val engine: AvPlayerEngine = newEngine()
        engine.setLooping(true)
        runPumped { engine.load(AudioSource.File(movie.path)) }
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        val seen = AtomicInt(-1)
        val between = AtomicInt(-1)
        // Main queue order: [the end (looping restart), a probe, the seek block of the call below, a second probe].
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        dispatch_async(dispatch_get_main_queue()) { between.value = engine.positionMs().toInt() }
        onBackgroundWhileMainIsBlocked { engine.seekTo(3_000L) }
        assertEquals(3_000L, engine.positionMs(), "control: the seek was accepted and answers at once")
        dispatch_async(dispatch_get_main_queue()) { seen.value = engine.positionMs().toInt() }
        assertEquals(-1, between.value, "control: main has not turned")
        pumpMainUntil("both probes to run") { seen.value != -1 && between.value != -1 }
        assertEquals(3_000, between.value, "after the looping restart ran, before the seek block: the accepted target was replaced by ${between.value}")
        assertEquals(3_000, seen.value, "after the seek block ran: the accepted target was replaced by ${seen.value}")
        engine.release()
    }
}
