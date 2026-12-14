package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Unit P round 3, `concurrency-storm` against the fixes of rounds 1 and 2: an engine that refuses (throws from) a seeded
 * share of its transport, setting and read calls, driven by four threads while the poll thread ticks. The refusals come
 * before the call's effect, so every refused call leaves the engine as it was.
 *
 * Contract sentences: `PlaybackEngine` "If a method throws anyway, the player settles instead of wedging" and the round 2
 * fix's reading of it, "the state never says `Playing` over a paused engine or `Ready`/`Paused` over a started one"; a
 * caller only ever hears the engine's own exception; nothing hangs.
 */
class AudioPlayerThrowingEngineStormAdvP3Test {

    @Test
    fun `refused engine calls under four threads never leave a state that contradicts the engine`() = runTest(timeout = HANG_GUARD) {
        val refusals: MutableStateFlow<Int> = MutableStateFlow(0)
        withContext(Dispatchers.Default) {
            for (seed in 1L..16L) {
                withTimeout(SEED_HANG_GUARD) {
                    val engine = OracleEngine()
                    engine.plan = { path: String -> OracleEngine.LoadPlan((path.length % 3).toLong()) }
                    val calls: MutableStateFlow<Long> = MutableStateFlow(0L)
                    engine.refuse = { name: String ->
                        val n: Long = calls.getAndUpdate { it + 1 }
                        val refused: Boolean = Random(seed * 1_000_033L + n).nextInt(25) == 0
                        if (refused) refusals.update { it + 1 }
                        refused
                    }
                    val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(positionUpdateIntervalMs = 1L), Dispatchers.Default)
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val foreign: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
                    val prepares: MutableStateFlow<List<Job>> = MutableStateFlow(emptyList())
                    val label = "seed $seed"

                    suspend fun guarded(block: suspend () -> Unit) {
                        try {
                            block()
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (refused: OracleEngine.Refused) {
                            // The engine's own exception: what the contract says the caller hears.
                        } catch (@Suppress("TooGenericExceptionCaught") other: Throwable) {
                            foreign.update { if (it.size < 10) it + "$other" else it }
                        }
                    }

                    player.prepare(AudioSource.File("/m/quick-first.mp3"))
                    val drivers: List<Job> = List(4) { id: Int ->
                        launch(Dispatchers.Default) {
                            val random = Random(seed * 131L + id)
                            repeat(500) { index: Int ->
                                guarded {
                                    when (random.nextInt(14)) {
                                        0, 1, 2 -> player.play()
                                        3, 4 -> player.pause()
                                        5 -> player.stop()
                                        6 -> player.seekTo(random.nextLong(0L, 12_000L))
                                        7 -> player.seekForward(random.nextLong(0L, 3_000L))
                                        8 -> player.replay()
                                        9 -> player.setPlaybackSpeed(0.5f + random.nextFloat())
                                        10 -> player.setVolume(random.nextFloat())
                                        11 -> if (index % 20 == 0) player.unload() else player.setMuted(random.nextBoolean())
                                        12 -> {
                                            // Launched once, outside the update block, which runs again when another update wins the race.
                                            val job: Job = scope.launch {
                                                guarded { player.prepare(AudioSource.File("/m/quick-${random.nextInt(1000)}.mp3")) }
                                            }
                                            prepares.update { it + job }
                                        }
                                        else -> player.setRepeatMode(RepeatMode.entries[random.nextInt(2)])
                                    }
                                }
                                // Paced on the event the player publishes, never on the clock: a delay of a
                                // millisecond costs a full timer tick on Windows and pushed the run past its bound.
                                if (random.nextInt(2) == 1) player.stateFlow.first { it !is PlayerState.Preparing }
                            }
                        }
                    }
                    drivers.joinAll()
                    prepares.value.joinAll()
                    while (engine.loadsInFlight.value > 0) yield()
                    engine.refuse = null
                    guarded { player.setMuted(player.isMutedFlow.value) }
                    guarded { player.setMuted(player.isMutedFlow.value) }
                    scope.cancel()

                    val state: PlayerState = player.stateFlow.value
                    val full = "$label state=$state started=${engine.started.value} holding=${engine.holding.value} refusals=${refusals.value}"
                    assertEquals(emptyList(), foreign.value, "a caller heard an exception that is not the engine's; $full")
                    assertEquals(emptyList(), engine.violations.value, "engine contract breached by the player; $full")
                    assertTrue(engine.maxLoads.value <= 1, "overlapping loads; $full")
                    assertTrue(state !is PlayerState.Preparing, "stuck in Preparing; $full")
                    when (state) {
                        is PlayerState.Playing -> assertTrue(engine.started.value && engine.holding.value, "Playing over a stopped engine; $full")
                        is PlayerState.Ready, is PlayerState.Paused -> assertTrue(!engine.started.value && engine.holding.value, "$state over a started engine; $full")
                        PlayerState.Idle -> assertTrue(!engine.holding.value, "Idle with a source loaded; $full")
                        else -> Unit
                    }
                    // Control by construction, not by how the storm happened to end: a prepared player whose engine
                    // starts and then refuses the rate hears the refusal and settles on Error.
                    engine.plan = { OracleEngine.LoadPlan(0L) } // the control load must not race a load timeout
                    player.prepare(AudioSource.File("/m/quick-control.mp3"))
                    val before: Int = refusals.value
                    engine.refuse = { name: String ->
                        val refused: Boolean = name == "setSpeed"
                        if (refused) refusals.update { it + 1 }
                        refused
                    }
                    guarded { player.play() }
                    assertTrue(refusals.value > before, "control: the engine refused the play; $full")
                    assertTrue(player.stateFlow.value is PlayerState.Error, "a refused play did not settle on Error: ${player.stateFlow.value}; $full")
                    engine.refuse = null
                    assertEquals(emptyList(), engine.violations.value, "engine contract breached by the forced refusal; $full")

                    player.release()
                    guarded { player.setMuted(false) }
                    assertEquals(1, engine.disposeCount.value, "dispose exactly once; $full")
                    assertTrue(!engine.holding.value, "a source survived release; $full")
                }
            }
        }
    }

    private companion object {
        /** Turns a wedged player into a failure that names its seed; never how a healthy run is judged. */
        val SEED_HANG_GUARD = 2.minutes
        val HANG_GUARD = 10.minutes
    }
}
