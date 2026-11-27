package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.volume

/**
 * Unit I, round 5 (concurrency-storm, "main draining"): thousands of calls queue up on the main queue while it does not
 * turn, a release lands in the middle, then main drains them all in one go. Sentences: `PlaybackEngine` "release takes the
 * loaded source out of service before it returns ... from then on nothing is reported for it and nothing reaches it",
 * "Never call the listener after release returns", docs 05 (iOS) "Every call that reaches AVPlayer is dispatched to main in order".
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineDrainAdvI5Test {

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
    fun aQueueOfCallsWithAReleaseInTheMiddleDrainsWithoutReachingTheReleasedSourceOrTheListener() {
        val seed = 20_271_207
        val random = Random(seed)
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val bystander: AvPlayerEngine = newEngine()
        runPumped {
            engine.load(AudioSource.File(movie.path))
            bystander.load(AudioSource.File(movie.path))
        }
        val bystanderPlayer: AVPlayer = checkNotNull(bystander.loadedPlayer)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val heard = AtomicInt(-1)
            val queued: Deferred<Unit> = scope.async {
                repeat(CALLS) { index: Int ->
                    if (index == CALLS / 2) {
                        engine.release()
                        heard.value = log.all.size
                    }
                    when (random.nextInt(6)) {
                        0 -> engine.start()
                        1 -> engine.pause()
                        2 -> engine.seekTo(random.nextLong(0L, 1_500L))
                        3 -> engine.setSpeed(1f + random.nextInt(2))
                        4 -> engine.setVolume(random.nextFloat())
                        else -> engine.setLooping(random.nextBoolean())
                    }
                }
                bystander.setVolume(0.3f)
            }
            assertNotNull(runBlocking { withTimeoutOrNull(20_000L) { queued.await() } }, "seed $seed: a call blocked while main stood still")
            assertEquals(0, tearDowns.value, "control: main has not turned, nothing is torn down yet")
            // A late end of the released item is queued behind everything above; it must not reach the listener.
            postPlayedToEnd(item)
            pumpMainUntil("the bystander's queued volume to be applied (the queue drained)") { bystanderPlayer.volume == 0.3f }
            pumpMainSlices(slices = 5) { }
            assertEquals(1, tearDowns.value, "seed $seed: the released session is torn down exactly once")
            assertFalse(engine.hasPlayer, "seed $seed: the calls queued after the release created or revived a session")
            assertEquals(heard.value, log.all.size, "seed $seed: the listener heard something after release() had returned")
            assertEquals(0L, engine.positionMs())
        } finally {
            engine.release()
            bystander.release()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }

    private companion object {
        const val CALLS: Int = 3_000
    }
}
