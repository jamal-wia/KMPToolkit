package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Unit P round 3, `concurrency-storm` + `hostile-engine`: the engine calls the player back from inside its own calls
 * (rounds 1-2's re-entrancy mechanism, [AudioPlayerEngineFuzzAdvP2FixTest] on one thread) while four real threads, the
 * poll thread and two collectors on `Dispatchers.Default` drive the same player at once.
 *
 * Contract sentences: `EngineAudioPlayer` KDoc "An engine that calls the player from inside one of its own calls is answered
 * the same way [as a collector]"; "none of them can overwrite a state another one just wrote"; the player never drives an
 * engine that holds nothing (a call made after a nested `unload` or `release`) and never starts a second load.
 */
class AudioPlayerEngineReentryThreadsAdvP3Test {

    @Test
    fun `an engine calling the player back from every call under real threads leaves state and engine in agreement`() = runTest(timeout = HANG_GUARD) {
        val tallies: MutableStateFlow<Long> = MutableStateFlow(0L)
        val reentries: MutableStateFlow<Long> = MutableStateFlow(0L)
        withContext(Dispatchers.Default) {
            for (seed in 1L..20L) {
                withTimeout(SEED_HANG_GUARD) {
                    val engine = OracleEngine()
                    engine.allowNested = true
                    engine.plan = { path: String -> OracleEngine.LoadPlan(if (path.contains("slow")) 6L else (path.length % 3).toLong()) }
                    val player: AudioPlayer = createAudioPlayer(
                        engine,
                        AudioPlayerConfig(positionUpdateIntervalMs = 1L, loadTimeout = if (seed % 2L == 0L) 4.milliseconds else 5.seconds),
                        Dispatchers.Default,
                    )
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val thrown: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
                    val prepares: MutableStateFlow<List<Job>> = MutableStateFlow(emptyList())
                    val label = "seed $seed"

                    fun record(what: String, cause: Throwable) {
                        thrown.update { if (it.size < 10) it + "$what: $cause" else it }
                    }

                    fun startPrepare(random: Random) {
                        val kind: String = listOf("ok", "slow", "quick")[random.nextInt(3)]
                        val source = AudioSource.File("/m/$kind-${random.nextInt(1000)}.mp3")
                        // Launched once, outside the update block, which runs again when another update wins the race.
                        val job: Job = scope.launch {
                            try {
                                player.prepare(source)
                            } catch (cancellation: CancellationException) {
                                throw cancellation
                            } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
                                record("prepare", cause)
                            }
                        }
                        prepares.update { it + job }
                    }

                    // Runs on whichever thread holds the player's lock, inside an engine call.
                    val counter: MutableStateFlow<Long> = MutableStateFlow(0L)
                    val depth: MutableStateFlow<Int> = MutableStateFlow(0)
                    engine.inside = { name: String ->
                        val n: Long = counter.getAndUpdate { it + 1 }
                        val random = Random(seed * 1_000_003L + n)
                        if (random.nextInt(6) == 0 && depth.value < 2) {
                            depth.update { it + 1 }
                            reentries.update { it + 1 }
                            try {
                                when (random.nextInt(14)) {
                                    0 -> player.play()
                                    1 -> player.pause()
                                    2 -> player.stop()
                                    3 -> player.seekTo(random.nextLong(0L, 11_000L))
                                    4 -> player.seekForward(random.nextLong(0L, 3_000L))
                                    5 -> player.replay()
                                    6 -> player.unload()
                                    7 -> player.setMuted(random.nextBoolean())
                                    8 -> player.setVolume(random.nextFloat())
                                    9 -> player.setRepeatMode(RepeatMode.entries[random.nextInt(2)])
                                    10 -> player.setPlaybackSpeed(0.5f + random.nextFloat())
                                    11 -> startPrepare(random)
                                    // No release from inside an engine call here: that shape reaches an engine that was already disposed (round 3
                                    // suspect P3-DISPOSED-CALL, adversarial/P/suspects/r3-DISPOSED-CALL.kt) and is kept out of this green test.
                                    12 -> player.pause()
                                    else -> player.seekBackward(random.nextLong(0L, 2_000L))
                                }
                            } finally {
                                depth.update { it - 1 }
                            }
                        }
                    }

                    suspend fun act(random: Random) {
                        try {
                            when (random.nextInt(16)) {
                                0, 1, 2 -> player.play()
                                3 -> player.pause()
                                4 -> player.stop()
                                5 -> player.seekTo(random.nextLong(0L, 12_000L))
                                6 -> player.seekForward(random.nextLong(0L, 4_000L))
                                7 -> player.replay()
                                8 -> player.setMuted(random.nextBoolean())
                                9 -> player.setPlaybackSpeed(0.25f + random.nextFloat() * 2f)
                                10 -> player.unload()
                                11, 12 -> startPrepare(random)
                                13 -> prepares.value.let { jobs: List<Job> -> if (jobs.isNotEmpty()) jobs[random.nextInt(jobs.size)].cancel() }
                                else -> player.setRepeatMode(RepeatMode.entries[random.nextInt(2)])
                            }
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
                            record("op", cause)
                        }
                        tallies.update { it + 1L }
                    }

                    val reacting: MutableStateFlow<Boolean> = MutableStateFlow(true)
                    val inFlight: MutableStateFlow<Int> = MutableStateFlow(0)
                    fun <T> watch(id: Int, flow: Flow<T>): Job = launch(Dispatchers.Default) {
                        val random = Random(seed * 7_919L + id)
                        flow.collect {
                            inFlight.update { it + 1 }
                            try {
                                if (reacting.value && random.nextInt(100) < 20) act(random)
                            } finally {
                                inFlight.update { it - 1 }
                            }
                        }
                    }
                    val watchers: List<Job> = listOf(watch(1, player.stateFlow), watch(2, player.playbackPositionFlow))

                    player.prepare(AudioSource.File("/m/quick-first.mp3"))
                    val drivers: List<Job> = List(4) { id: Int ->
                        launch(Dispatchers.Default) {
                            val random = Random(seed * 131L + id)
                            repeat(500) {
                                act(random)
                                // Paced on the event the player publishes, never on the clock: a delay of a
                                // millisecond costs a full timer tick on Windows and pushed the run past its bound.
                                if (random.nextInt(2) == 1) player.stateFlow.first { it !is PlayerState.Preparing }
                            }
                        }
                    }
                    drivers.joinAll()
                    reacting.value = false
                    while (inFlight.value > 0) yield()
                    repeat(50) { yield() }
                    while (inFlight.value > 0) yield()
                    // Nothing re-enters any more; a barrier through the player's lock makes sure no re-entry is still running,
                    // so no further prepare can be started from inside an engine call. Then every prepare ever started is joined.
                    engine.inside = null
                    repeat(2) { player.setMuted(player.isMutedFlow.value) }
                    var joined: Int
                    do {
                        val started: List<Job> = prepares.value
                        joined = started.size
                        started.joinAll()
                    } while (prepares.value.size != joined)
                    while (engine.loadsInFlight.value > 0) yield()
                    repeat(2) { player.setMuted(player.isMutedFlow.value) }
                    watchers.forEach { it.cancel() }
                    scope.cancel()

                    val state: PlayerState = player.stateFlow.value
                    val full = "$label state=$state position=${player.playbackPositionFlow.value} loads=${engine.loadCount.value} releases=${engine.releaseCount.value}"
                    assertEquals(emptyList(), thrown.value, "a public call threw; $full")
                    assertEquals(emptyList(), engine.violations.value, "engine contract breached by the player; $full")
                    assertTrue(engine.maxLoads.value <= 1, "overlapping loads; $full")
                    assertTrue(state !is PlayerState.Preparing, "stuck in Preparing; $full")
                    assertEquals(state.isPlayable, engine.holding.value, "playable state vs the engine's source; $full")
                    when (state) {
                        is PlayerState.Playing -> assertTrue(engine.started.value, "Playing over a stopped engine; $full")
                        is PlayerState.Ready, is PlayerState.Paused -> assertTrue(!engine.started.value, "$state over a started engine; $full")
                        PlayerState.Idle -> assertEquals(0L, player.playbackPositionFlow.value, "Idle with a moved playhead; $full")
                        else -> Unit
                    }
                    if (state.isPlayable) {
                        val effective: Float = if (player.isMutedFlow.value) 0f else player.volumeFlow.value
                        assertEquals(effective, engine.appliedVolume.value, "engine volume; $full")
                        assertEquals(player.repeatModeFlow.value == RepeatMode.One, engine.appliedLooping.value, "engine looping; $full")
                    }
                    if (state is PlayerState.Playing) assertEquals(player.playbackSpeedFlow.value, engine.appliedSpeed.value, "engine speed; $full")
                    // Control by construction, not by how often the storm happened to re-enter: a prepared player told to
                    // play calls the engine, and the engine calls it back from inside that very call.
                    val before: Long = reentries.value
                    engine.plan = { OracleEngine.LoadPlan(0L) } // the control load must not race a load timeout
                    player.prepare(AudioSource.File("/m/quick-control.mp3"))
                    engine.inside = { name: String ->
                        if (name == "start") {
                            reentries.update { it + 1 }
                            player.pause()
                        }
                    }
                    player.play()
                    engine.inside = null
                    assertEquals(before + 1L, reentries.value, "control: the engine re-entered the player; $full")
                    assertEquals(emptyList(), engine.violations.value, "engine contract breached by the forced re-entry; $full")

                    player.release()
                    repeat(2) { player.setMuted(false) }
                    assertEquals(1, engine.disposeCount.value, "dispose exactly once; $full")
                    assertTrue(!engine.holding.value, "a source survived release; $full")
                    assertEquals(emptyList(), engine.violations.value, "engine contract breached at teardown; $full")
                }
            }
        }
        assertTrue(tallies.value >= 40_000L, "control: every driver operation ran, saw ${tallies.value}")
    }

    private companion object {
        /** Turns a wedged player into a failure that names its seed; never how a healthy run is judged. */
        val SEED_HANG_GUARD = 2.minutes
        val HANG_GUARD = 10.minutes
    }
}
