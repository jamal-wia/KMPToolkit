package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Breaker round 1 of group sync-1 (ticket 7.0.0, the `@Volatile` replacement, plan row AP-1): attacks on the player's
 * `released` flag, now a state cell read without the lock by the fast path of `prepare`. The contract
 * ([AudioPlayer], [PlayerState.Error]): `prepare` after `release` reports `Error(AudioPlayerReleasedException)`, the
 * same instance every time, and loads nothing. The fast path is the only place that turns "released" into that
 * error: if its unlocked read missed a `release` made on another thread, the slow path would find the load not
 * current and return with the state still `Idle`, so these tests turn red when the cell's write is not visible to a
 * reader on another thread, or when the fast path stops reading the cell.
 *
 * Real threads (`Dispatchers.Default`) with hang bounds only; no timing assertion, no sleep.
 */
class AudioPlayerSyncBreakerR1Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/sync-1-breaker.mp3")

    /** A thread-safe engine that only counts: loads succeed at once, `dispose` completes [disposed]. */
    private class CountingEngine : PlaybackEngine {
        val loads: MutableStateFlow<Int> = MutableStateFlow(0)
        val disposals: MutableStateFlow<Int> = MutableStateFlow(0)
        val disposed: CompletableDeferred<Unit> = CompletableDeferred()

        override fun setListener(listener: PlaybackEngineListener?) = Unit
        override suspend fun load(source: AudioSource) {
            loads.update { it + 1 }
        }
        override fun start() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setLooping(looping: Boolean) = Unit
        override fun durationMs(): Long = 10_000L
        override fun positionMs(): Long = 0L
        override fun release() = Unit
        override fun dispose() {
            disposals.update { it + 1 }
            disposed.complete(Unit)
        }
    }

    /**
     * Defect class: lost visibility. `release` returns on one worker thread, `prepare` then runs on another: it must
     * see the flag and answer with the released error without touching the engine.
     */
    @Test
    fun `prepare on one thread after release on another reports the released error and loads nothing`() =
        runTest(timeout = 120.seconds) {
            withContext(Dispatchers.Default) {
                repeat(ROUNDS) { round: Int ->
                    val engine = CountingEngine()
                    val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), Dispatchers.Default)
                    launch(Dispatchers.Default) { player.release() }.join()

                    val answer: PlayerState = async(Dispatchers.Default) {
                        player.prepare(source)
                        player.stateFlow.value
                    }.await()

                    val error: PlayerState.Error = assertIs<PlayerState.Error>(answer, "round $round: state $answer")
                    assertIs<AudioPlayerReleasedException>(error.cause, "round $round: cause ${error.cause}")
                    assertEquals(0, engine.loads.value, "round $round: a released player loaded a source")
                }
            }
        }

    /**
     * Defect class: race between the unlocked check and the locked write. `prepare` and `release` start together on
     * two threads; whichever wins, every later `prepare` answers with the one released error, the engine is disposed
     * exactly once, and at most the racing load reached it.
     */
    @Test
    fun `prepare racing release leaves one released answer and disposes the engine once`() =
        runTest(timeout = 120.seconds) {
            withContext(Dispatchers.Default) {
                repeat(ROUNDS) { round: Int ->
                    val engine = CountingEngine()
                    val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), Dispatchers.Default)
                    val go: CompletableDeferred<Unit> = CompletableDeferred()
                    val racers: List<Job> = listOf(
                        launch(Dispatchers.Default) {
                            go.await()
                            player.prepare(source)
                        },
                        launch(Dispatchers.Default) {
                            go.await()
                            player.release()
                        },
                    )
                    go.complete(Unit)
                    withTimeout(HANG_BOUND) { racers.joinAll() }

                    player.prepare(source)
                    val first: PlayerState = player.stateFlow.value
                    player.prepare(source)
                    val second: PlayerState = player.stateFlow.value

                    val firstError: PlayerState.Error = assertIs<PlayerState.Error>(first, "round $round: state $first")
                    val secondError: PlayerState.Error = assertIs<PlayerState.Error>(second, "round $round: state $second")
                    assertIs<AudioPlayerReleasedException>(firstError.cause, "round $round: cause ${firstError.cause}")
                    assertSame(firstError.cause, secondError.cause, "round $round: the released answer changed")
                    withTimeout(HANG_BOUND) { engine.disposed.await() }
                    assertEquals(1, engine.disposals.value, "round $round: the engine was disposed more than once")
                    assertTrue(engine.loads.value <= 1, "round $round: ${engine.loads.value} loads after release")
                }
            }
        }

    private companion object {
        const val ROUNDS: Int = 300
        val HANG_BOUND: Duration = 10.seconds
    }
}
