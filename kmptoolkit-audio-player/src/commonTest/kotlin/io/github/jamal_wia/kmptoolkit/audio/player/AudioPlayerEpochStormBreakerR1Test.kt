package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * Breaker round 1 of group grp-b (ticket 7.0.0): the source epoch (G2) and the dispose rule (G3) under real threads.
 * The executor's report names this as not attacked ("no real-thread stress of the epochs").
 *
 * A reporter on [Dispatchers.Default] fires completions, failures and stalls through the listener while the test
 * thread unloads at a seeded moment. Whatever interleaving the threads pick, every report either ran before
 * `unload` (which resets the state) or after it (where nothing is loaded, so it is stale), so once both are done the
 * player must be `Idle`, not buffering, and a following `prepare` must reach a clean `Ready`. A report that slipped
 * past the epoch, an action that threw on the reporter's thread, or a deadlock between the reporter draining the
 * queue and the transition holding the lock, all fail it. Hang bound: `runTest(timeout)`. Seeded; `seed=` in every
 * message.
 */
class AudioPlayerEpochStormBreakerR1Test {

    @Test
    fun `reports racing unload on real threads never outlive the unload`() = runTest(timeout = 120.seconds) {
        withContext(Dispatchers.Default) {
            repeat(ITERATIONS) { iteration: Int ->
                val seed: Int = SEED + iteration
                val random = Random(seed)
                val engine = RecordingPlaybackEngine(duration = 10_000L)
                val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE))
                player.prepare(AudioSource.Asset("a.mp3"))
                player.play()
                val listener: PlaybackEngineListener = requireNotNull(engine.listener)
                val go = CompletableDeferred<Unit>()
                val reporterSeed: Int = random.nextInt()
                val reporter: Job = launch(Dispatchers.Default) {
                    val reports = Random(reporterSeed)
                    go.await()
                    repeat(REPORTS) {
                        when (reports.nextInt(4)) {
                            0 -> listener.onBufferingChanged(true)
                            1 -> listener.onBufferingChanged(false)
                            2 -> listener.onCompleted()
                            else -> listener.onFailed(IllegalStateException("storm"))
                        }
                    }
                }
                go.complete(Unit)
                repeat(random.nextInt(MAX_YIELDS)) { yield() }
                player.unload()
                reporter.join()

                assertEquals(PlayerState.Idle, player.stateFlow.value, "seed=$seed")
                assertFalse(player.isBufferingFlow.value, "seed=$seed: buffering after unload")
                assertEquals(0L, player.playbackPositionFlow.value, "seed=$seed")

                player.prepare(AudioSource.Asset("b.mp3"))
                assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "seed=$seed: a stale report reached B")
                assertFalse(player.isBufferingFlow.value, "seed=$seed: a stale stall reached B")

                player.release()
                player.release()
                assertEquals(1, engine.disposeCount, "seed=$seed")
                assertEquals("dispose", engine.freeLog.last(), "seed=$seed: ${engine.freeLog}")
                assertEquals(1, engine.maxConcurrentLoads, "seed=$seed")
                assertEquals(0, engine.releasesDuringLoad, "seed=$seed")
            }
        }
    }

    private companion object {
        const val SEED: Int = 70_001
        const val ITERATIONS: Int = 200
        const val REPORTS: Int = 200
        const val MAX_YIELDS: Int = 50
    }
}
