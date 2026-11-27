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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatus
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerItemStatusUnknown

/**
 * Unit I, round 4 (hostile-engine, platform seams): status reports that flip in every order, a release from inside a
 * monitor tick, and notifications from foreign threads while a load waits for its caller. Sentences: docs 05 (iOS)
 * "turns each into `Error(IllegalStateException)` at most once per loaded source"; `PlaybackEngine` "Never call the
 * listener after [release] returns"; docs 05 (iOS) "a failure that arrives after the load's main-thread work finished but
 * before `load` returned to its caller is thrown by that `load` ..., never delivered through `onFailed`".
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineHostileSeamsAdvI4Test {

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
    fun statusReportsFlippingInEveryOrderProduceExactlyOneFailureReport() {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val mode = AtomicInt(0) // 0 real, 1 Failed, 2 ReadyToPlay, 3 Failed, 4 Unknown
        val consults = AtomicInt(0)
        engine.itemStatusOf = { item: AVPlayerItem ->
            consults.addAndGet(1)
            when (mode.value) {
                1, 3 -> AVPlayerItemStatusFailed
                2 -> AVPlayerItemStatusReadyToPlay
                4 -> AVPlayerItemStatusUnknown
                else -> item.status
            }
        }
        runPumped {
            engine.load(AudioSource.File(movie.path))
            assertTrue(log.outcomes.isEmpty(), "control: a healthy load reports nothing")
            var seen: Int = consults.value
            for (next: Int in listOf(1, 2, 3, 4, 2, 1)) {
                mode.value = next
                val target: Int = seen + 6
                awaitCondition("six more status reads in mode $next") { consults.value >= target }
                seen = consults.value
            }
            val failures: List<String> = log.outcomes
            assertEquals(1, failures.size, "a failure that was reported once is not reported again: $failures")
            assertTrue(failures.single().startsWith("failed:"), "the one report is a failure: $failures")
            engine.release()
        }
        pumpMainSlices(slices = 2) { }
    }

    @Test
    fun aReleaseFromInsideAMonitorTickSilencesTheRestOfThatTickAndEveryLaterOne() {
        val failing = AtomicInt(0)
        val releasedInside = AtomicInt(0)

        fun rig(releaseInsideTick: Boolean): Pair<AvPlayerEngine, EventLog> {
            val engine: AvPlayerEngine = newEngine()
            val log = EventLog()
            engine.setListener(log)
            val ticks = AtomicInt(0)
            engine.stalledOf = { _ ->
                if (releaseInsideTick && ticks.addAndGet(1) == 3) {
                    failing.value = 1
                    releasedInside.value = 1
                    engine.release()
                }
                false
            }
            engine.itemStatusOf = { item: AVPlayerItem -> if (failing.value == 1) AVPlayerItemStatusFailed else item.status }
            return engine to log
        }

        val (victim: AvPlayerEngine, victimLog: EventLog) = rig(releaseInsideTick = true)
        runPumped {
            victim.load(AudioSource.File(movie.path))
            awaitCondition("the tick that releases from inside the hook") { releasedInside.value == 1 }
            awaitMonitorIntervals(movie.path)
        }
        pumpMainSlices(slices = 3) { }
        assertEquals(emptyList(), victimLog.outcomes, "the failing status read after the release was reported")
        assertFalse(victim.hasPlayer, "the release from inside the tick took the session out of service")

        // Control: the same failing status without the release is reported.
        failing.value = 0
        val (control: AvPlayerEngine, controlLog: EventLog) = rig(releaseInsideTick = false)
        runPumped {
            control.load(AudioSource.File(movie.path))
            failing.value = 1
            awaitCondition("the control's failure report") { controlLog.outcomes.isNotEmpty() }
            control.release()
        }
        assertEquals(1, controlLog.outcomes.size, "control: exactly one report without the release")
        pumpMainSlices(slices = 2) { }
    }

    @Test
    fun notificationsFromForeignThreadsWhileALoadWaitsForItsCallerAreHandledByTheContract() {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val rig = DoneWindowRig(engine, movie.path)
        val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            rig.runLoadToTheDoneWindow()
            val item: AVPlayerItem = assertNotNull(engine.loadedItem)
            val posts = background.async {
                (0 until 4).map { worker: Int ->
                    async {
                        repeat(25) {
                            postPlayedToEnd(item)
                            if (worker == 0 && it == 0) postFailure(item, "adv.i4.window", 7L)
                        }
                    }
                }.awaitAll()
            }
            pumpMainUntil("the four posting threads to finish") { posts.isCompleted }
            // The posts are delivered on main, in the order they were made: a few slices take them all.
            pumpMainSlices(slices = 5) { }
            assertEquals(emptyList(), log.outcomes, "nothing is reported to the listener for a load that has not returned")

            rig.dispatcher.drain()
            val result: Result<Unit> = checkNotNull(rig.outcome.value) { "the load never returned" }
            assertTrue(result.isFailure, "the failure that arrived in the window is thrown by load")
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("adv.i4.window"), "the thrown failure is the posted one")
            assertFalse(engine.hasPlayer, "a failed load leaves nothing loaded")
            pumpMainSlices(slices = 3) { }
            assertEquals(1, rig.tearDowns.value, "the session is torn down exactly once")
            assertEquals(emptyList(), log.outcomes, "and the listener never heard it")
        } finally {
            background.cancel()
            rig.finish()
        }
    }
}
