package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 4 fix: the chain of "this load and every load before it has unwound" completions must unwind in a loop, whatever
 * the depth and the order the callers went away in, and a cancelled prepare that was swapped for a spent placeholder must still
 * make a later prepare wait for the whole unwind.
 *
 * Sentences: guide, Cancellation: "the engine only ever runs one load at a time, even when a middle `prepare` is cancelled while a
 * newer one and the first are still waiting on each other"; `prepare` "Honors cancellation".
 */
class AudioPlayerPileUpFixAdvP4Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/pile-fix.mp3")

    private fun slowUnwindEngine(): RecordingPlaybackEngine = RecordingPlaybackEngine().apply {
        loadDelayMs = Long.MAX_VALUE
        unwindDelayMs = 1_000L
    }

    @Test
    fun `twenty thousand cancelled prepares behind one slow unwind still hand over the engine`() = runTest(timeout = 120.seconds) {
        val engine: RecordingPlaybackEngine = slowUnwindEngine()
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE), StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            var waiting: Job = scope.launch { player.prepare(source) }
            runCurrent()
            for (step in 0 until 20_000) {
                val next: Job = scope.launch { player.prepare(source) }
                runCurrent()
                waiting.cancel()
                runCurrent()
                waiting = next
                if (step == 0) {
                    assertEquals(1, engine.activeLoads, "control: the first load is still unwinding")
                    engine.loadDelayMs = 0L
                    engine.unwindDelayMs = 0L
                }
            }
            assertTrue(waiting.isActive, "control: the last prepare still waits")
            advanceTimeBy(1_000L)
            runCurrent()
            assertTrue(waiting.isCompleted, "the last prepare never got its turn")
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
            assertEquals(1, engine.maxConcurrentLoads)
        } finally {
            scope.cancel()
            player.release()
        }
    }

    @Test
    fun `callers cancelled newest first behind one slow unwind still hand over the engine`() = runTest(timeout = 120.seconds) {
        val engine: RecordingPlaybackEngine = slowUnwindEngine()
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE), StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val jobs: MutableList<Job> = mutableListOf()
            for (step in 0 until 3_000) {
                jobs += scope.launch { player.prepare(source) }
                runCurrent()
                if (step == 0) {
                    // The first prepare is the one that is running; every later one waits behind it.
                    assertEquals(1, engine.activeLoads, "control: the first load runs on the engine")
                }
            }
            engine.loadDelayMs = 0L
            engine.unwindDelayMs = 0L
            for (index in jobs.lastIndex - 1 downTo 0) jobs[index].cancel()
            runCurrent()
            advanceTimeBy(1_000L)
            runCurrent()
            val last: Job = jobs.last()
            assertTrue(last.isCompleted, "the last prepare never got its turn")
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
            assertEquals(1, engine.maxConcurrentLoads, "two loads ran on one engine")
            assertEquals(0, engine.activeLoads)
        } finally {
            scope.cancel()
            player.release()
        }
    }

    @Test
    fun `a prepare after a cancelled one still waits for the cancelled one's engine unwind`() = runTest(timeout = 60.seconds) {
        val engine: RecordingPlaybackEngine = slowUnwindEngine()
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE), StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val first: Job = scope.launch { player.prepare(source) }
            runCurrent()
            assertEquals(1, engine.activeLoads, "control: the first load runs")
            first.cancel()
            runCurrent()
            assertEquals(PlayerState.Preparing, player.stateFlow.value, "control: the cancelled load is still unwinding on the engine")
            engine.loadDelayMs = 0L
            engine.unwindDelayMs = 0L
            val second: Job = scope.launch { player.prepare(source) }
            runCurrent()
            assertTrue(second.isActive, "the next prepare must wait for the unwind")
            advanceTimeBy(1_000L)
            runCurrent()
            assertTrue(second.isCompleted, "the next prepare never started after the unwind")
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
            assertEquals(1, engine.maxConcurrentLoads, "two loads ran on one engine")
        } finally {
            scope.cancel()
            player.release()
        }
    }
}
