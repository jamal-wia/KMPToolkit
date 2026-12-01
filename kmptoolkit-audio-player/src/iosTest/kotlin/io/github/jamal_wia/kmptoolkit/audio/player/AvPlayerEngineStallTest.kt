package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayer

/**
 * D2 (PLAN 5.5): the monitor turns a stall into `onBufferingChanged`, once per change. No local item can really stall,
 * so the test replaces the one value the monitor reads (`stalledOf`); the mapping itself is covered by
 * `AvPlayerMappingTest`. Assertions look only at what was reported after the hook took over, because a real
 * `WaitingToPlay` at the start may report one transition before it.
 */
class AvPlayerEngineStallTest {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private suspend fun drainMain(rounds: Int = 5) {
        repeat(rounds) { withContext(Dispatchers.Main) { } }
    }

    @Test
    fun aStallIsReportedOncePerChangeAndNeverRepeated() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val consulted = AtomicInt(0)
        val stalled = AtomicInt(0)
        engine.stalledOf = { _: AVPlayer ->
            consulted.addAndGet(1)
            stalled.value == 1
        }
        awaitCondition("the monitor settled on not stalled") { consulted.value >= 3 }
        val mark: Int = log.all.size

        stalled.value = 1
        awaitCondition("the stall report") { log.all.size > mark }
        val atStall: Int = consulted.value
        awaitCondition("more ticks while still stalled") { consulted.value > atStall + 4 }
        stalled.value = 0
        awaitCondition("the end of the stall report") { log.all.size > mark + 1 }
        val atEnd: Int = consulted.value
        awaitCondition("more ticks while not stalled") { consulted.value > atEnd + 4 }

        assertEquals(listOf("buffering:true", "buffering:false"), log.all.drop(mark))
        engine.release()
    }

    @Test
    fun aStallFlipAfterReleaseReportsNothing() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val consulted = AtomicInt(0)
        val stalled = AtomicInt(0)
        engine.stalledOf = { _: AVPlayer ->
            consulted.addAndGet(1)
            stalled.value == 1
        }
        awaitCondition("the monitor consulting the hook") { consulted.value >= 3 } // control: the hook is live
        val mark: Int = log.all.size

        engine.release()
        drainMain()
        val afterTeardown: Int = consulted.value
        stalled.value = 1
        awaitMonitorIntervals(movie.path) // five real monitor intervals, longer than any tick the released session could still make

        assertEquals(afterTeardown, consulted.value, "the dropped session's monitor still read the stall")
        assertEquals(emptyList(), log.all.drop(mark))
    }
}
