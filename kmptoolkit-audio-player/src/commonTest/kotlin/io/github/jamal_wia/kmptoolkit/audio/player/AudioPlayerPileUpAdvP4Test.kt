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
 * Unit P round 4, `resource-starvation`: many callers cancelled while they wait behind one load that unwinds slowly.
 *
 * Contract sentences: "the newer one starts only after the older one has finished unwinding" (guide, Replacing a load in
 * flight), "Rapid switching is safe too: the engine only ever runs one load at a time, even when a middle `prepare` is
 * cancelled while a newer one and the first are still waiting on each other" (guide, Cancellation), and `prepare`
 * "Honors cancellation".
 */
class AudioPlayerPileUpAdvP4Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/pile.mp3")

    private fun pileUp(depth: Int) = runTest(timeout = 120.seconds) {
        val engine = RecordingPlaybackEngine().apply {
            loadDelayMs = Long.MAX_VALUE
            unwindDelayMs = 1_000L
        }
        val player: AudioPlayer = createAudioPlayer(
            engine,
            AudioPlayerConfig(loadTimeout = Duration.INFINITE),
            StandardTestDispatcher(testScheduler),
        )
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            var waiting: Job = scope.launch { player.prepare(source) }
            runCurrent()
            assertEquals(1, engine.activeLoads, "control: the first load runs on the engine")
            for (step in 0 until depth) {
                val next: Job = scope.launch { player.prepare(source) }
                runCurrent()
                // The caller of the previous prepare goes away while it still waits for the unwinding load.
                waiting.cancel()
                runCurrent()
                waiting = next
                if (step == 0) {
                    // The first load was cancelled by the second prepare and is now unwinding for 1000 ms; later loads are instant.
                    assertEquals(1, engine.activeLoads, "control: the first load is still unwinding")
                    engine.loadDelayMs = 0L
                    engine.unwindDelayMs = 0L
                }
            }
            assertTrue(waiting.isActive, "control: the last prepare still waits for the unwinding load")
            advanceTimeBy(1_000L)
            runCurrent()
            assertTrue(waiting.isCompleted, "depth $depth: the last prepare never got its turn after the first load unwound")
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "depth $depth")
            assertEquals(1, engine.maxConcurrentLoads, "depth $depth: two loads ran on one engine")
            assertEquals(0, engine.activeLoads, "depth $depth")
            player.prepare(source)
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "depth $depth: a later prepare must still work")
        } finally {
            scope.cancel()
            player.release()
        }
    }

    @Test
    fun `sixty cancelled prepares behind one slow unwind give the last one its turn`() = pileUp(60)

    @Test
    fun `fifteen hundred cancelled prepares behind one slow unwind give the last one its turn`() = pileUp(1_500)
}
