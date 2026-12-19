package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayerItem

/**
 * Unit I, round 1 (attack character catalogue): real playback to the real end, and many load/release cycles.
 * `PlaybackEngine`: "A completion describes the playhead when it was reported ... an engine that stops at its end
 * resumes from the seek target", and "release frees the loaded source and keeps the engine reusable".
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineRealPlaybackAdvI1Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private suspend fun AvPlayerEngine.itemOnMain(): AVPlayerItem =
        withContext(Dispatchers.Main) { checkNotNull(loadedItem) { "no item loaded" } }

    private fun completions(log: EventLog): Int = log.outcomes.count { it == "completed" }

    /** "A completion describes the playhead when it was reported": at the real end the position is at the end. */
    @Test
    fun aRealCompletionIsReportedWithThePlayheadAtTheEnd() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        val positionAtCompletion = AtomicInt(-1)
        engine.setListener(
            object : PlaybackEngineListener {
                override fun onCompleted() {
                    positionAtCompletion.value = engine.positionMs().toInt()
                    log.onCompleted()
                }

                override fun onFailed(cause: Throwable) = log.onFailed(cause)
                override fun onBufferingChanged(isBuffering: Boolean) = Unit
            },
        )
        engine.load(AudioSource.File(movie.path))
        val duration: Long = engine.durationMs()
        engine.start()
        awaitCondition("the real completion") { completions(log) == 1 }
        val position: Long = positionAtCompletion.value.toLong()
        assertTrue(
            position in (duration - 150L)..duration,
            "the completion described a playhead of $position ms in a source of $duration ms",
        )
        engine.release()
    }

    /** "An engine that stops at its end resumes from the seek target": seek back after the end, start, complete again. */
    @Test
    fun aSeekAndStartAfterTheEndPlayFromTheTargetAndCompleteAgain() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        engine.start()
        awaitCondition("the first completion") { completions(log) == 1 }

        engine.seekTo(1_000L)
        assertEquals(1_000L, engine.positionMs(), "the target must be reported at once")
        engine.start()
        awaitCondition("the second completion after the replay (position ${engine.positionMs()})") {
            completions(log) == 2
        }
        assertEquals(2, completions(log), "exactly two completions")
        assertTrue(log.outcomes.none { it.startsWith("failed") }, "a failure was reported: ${log.outcomes}")
        engine.release()
    }

    /** Load and release from both threads: one teardown per session, nothing of an old session ever reaches the listener. */
    @Test
    fun loadAndReleaseFromBothThreadsTearDownOncePerSessionAndLeaveTheListenerQuiet() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val items: MutableList<AVPlayerItem> = mutableListOf()
        val cycles = 2
        repeat(cycles) { cycle: Int ->
            engine.load(AudioSource.File(movie.path))
            items += engine.itemOnMain()
            engine.start()
            if (cycle % 2 == 0) engine.release() else withContext(Dispatchers.Default) { engine.release() }
            assertFalse(engine.hasPlayer, "cycle $cycle: the released session is still held")
        }
        awaitCondition("the ${cycles} teardowns (now ${tearDowns.value})") { tearDowns.value >= cycles }
        repeat(5) { withContext(Dispatchers.Main) { } }
        assertEquals(cycles, tearDowns.value, "one teardown per session")
        items.forEach { item: AVPlayerItem ->
            postPlayedToEnd(item)
            postFailure(item, "adv.i1", 9)
        }
        awaitMonitorIntervals(movie.path)
        repeat(5) { withContext(Dispatchers.Main) { } }
        assertEquals(emptyList(), log.outcomes, "an old session reached the listener")
    }
}
