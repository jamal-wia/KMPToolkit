// SUSPECT r3-S1. Copy to kmptoolkit-audio-player/src/iosTest/kotlin/io/github/jamal_wia/kmptoolkit/audio/player/AvPlayerEngineStarvedMainAdvI3Test.kt and run:
// ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-audio-player:iosSimulatorArm64Test --rerun --tests 'io.github.jamal_wia.kmptoolkit.audio.player.AvPlayerEngineStarvedMainAdvI3Test'
package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Unit I, round 3 (resource-starvation): the main queue is not turning (a busy or blocked main thread) while the caller
 * cancels a load. `PlaybackEngine`: "[load] honors cancellation and returns promptly after it, whatever the native side
 * does ... Cancelled, it leaves nothing loaded."
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineStarvedMainAdvI3Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    /**
     * The load is parked on its hop to main (this thread, the main thread, does not pump the queue while the test body
     * runs), its caller is cancelled, and the load must return without the main queue's help. Control: once the queue
     * turns the load does end, with nothing loaded and one teardown.
     */
    @Test
    fun aCancelledLoadReturnsWhileTheMainQueueIsNotTurning() {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val scope = CoroutineScope(SupervisorJob())
        try {
            val outcome: MutableStateFlow<Result<Unit>?> = MutableStateFlow(null)
            val load: Deferred<Unit> = scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                outcome.value = runCatching { engine.load(AudioSource.File(movie.path)) }
            }
            assertFalse(load.isCompleted, "control: the load is parked on its hop to main")
            assertFalse(engine.hasPlayer, "control: the main queue has not turned, so no session exists yet")
            load.cancel()
            val returned: Boolean = runBlocking {
                withTimeoutOrNull(2_000L) {
                    load.join()
                    true
                }
            } == true
            val sessionWhileStarved: Boolean = engine.hasPlayer
            pumpMainUntil("the cancelled load to settle once main turns") { load.isCompleted }
            pumpMainSlices(slices = 3) { }
            assertFalse(engine.hasPlayer, "a cancelled load left a session loaded")
            assertTrue(tearDowns.value <= 1, "more than one teardown for one session: ${tearDowns.value}")
            assertFalse(sessionWhileStarved, "control: no session existed while main was starved")
            assertTrue(returned, "a cancelled load did not return until the main queue turned (load.isCompleted was false for 2 s)")
            assertEquals(true, outcome.value?.isFailure, "the cancelled load must not complete successfully: ${outcome.value}")
        } finally {
            engine.release()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }
}
