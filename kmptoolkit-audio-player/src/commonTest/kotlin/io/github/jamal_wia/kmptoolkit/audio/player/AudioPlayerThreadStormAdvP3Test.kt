package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Unit P round 3, `concurrency-storm`: many callers on real threads (`Dispatchers.Default`) against ONE player, every
 * public operation at once, prepares abandoned by cancellation at random moments, load deadlines of 3 ms racing both,
 * and (second test) two more threads reporting completion, failure and stalls from the engine side.
 *
 * Contract sentences checked (`AudioPlayer` threading section and `PlaybackEngine` "Contract for implementors"):
 * "Every transition is serialized inside the player ... so none of them can overwrite a state another one just wrote";
 * "The player never runs two loads on one engine at once"; "[dispose] ... Called exactly once, from `AudioPlayer.release()`,
 * after the last [release] ... nothing is called afterwards"; "a load that did not finish leaves nothing loaded"; a state
 * must agree with the engine once everything has stopped moving.
 */
class AudioPlayerThreadStormAdvP3Test {

    private fun plan(path: String): OracleEngine.LoadPlan = when {
        path.contains("bad") -> OracleEngine.LoadPlan(1L, fails = true)
        path.contains("slow") -> OracleEngine.LoadPlan(12L)
        path.contains("quick") -> OracleEngine.LoadPlan(0L)
        else -> OracleEngine.LoadPlan((path.length % 4).toLong())
    }

    private suspend fun storm(seed: Long, reports: Boolean, tallies: MutableStateFlow<Long>) {
        withContext(Dispatchers.Default) {
            withTimeout(SEED_HANG_GUARD) {
                val engine = OracleEngine()
                engine.plan = ::plan
                val deadline: Duration = if (seed % 2L == 0L) Duration.INFINITE else 3.milliseconds
                val player: AudioPlayer = createAudioPlayer(
                    engine,
                    AudioPlayerConfig(positionUpdateIntervalMs = 1L, loadTimeout = deadline),
                    Dispatchers.Default,
                )
                val thrown: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
                val prepares: MutableStateFlow<List<Job>> = MutableStateFlow(emptyList())
                val jobScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val floats: List<Float> = listOf(Float.NaN, -0f, 0f, 0.1f, 0.5f, 1f, 2.5f, 7f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)
                val label = "seed $seed reports=$reports deadline=$deadline"

                fun record(what: String, cause: Throwable) {
                    thrown.update { if (it.size < 10) it + "$what: $cause" else it }
                }

                // Driver operations done so far; the reporters are paced on it, never on the clock.
                val driven: MutableStateFlow<Long> = MutableStateFlow(0L)

                suspend fun act(random: Random) {
                    val dice: Int = random.nextInt(100)
                    try {
                        when {
                            dice < 14 -> player.play()
                            dice < 22 -> player.pause()
                            dice < 26 -> player.stop()
                            dice < 34 -> player.seekTo(random.nextLong(0L, 12_000L))
                            dice < 37 -> player.seekForward(random.nextLong(0L, 5_000L))
                            dice < 40 -> player.seekBackward(random.nextLong(0L, 5_000L))
                            dice < 43 -> player.replay()
                            dice < 47 -> player.setPlaybackSpeed(floats[random.nextInt(floats.size)])
                            dice < 51 -> player.setVolume(floats[random.nextInt(floats.size)])
                            dice < 54 -> player.setMuted(random.nextBoolean())
                            dice < 57 -> player.setRepeatMode(RepeatMode.entries[random.nextInt(2)])
                            dice < 59 -> player.unload()
                            dice < 67 -> {
                                val kind: String = listOf("ok", "bad", "slow", "quick")[random.nextInt(4)]
                                val source = AudioSource.File("/m/$kind-${random.nextInt(1000)}.mp3")
                                // Launched once, outside the update block, which runs again when another update wins the race.
                                val job: Job = jobScope.launch {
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
                            dice < 71 -> prepares.value.let { jobs: List<Job> -> if (jobs.isNotEmpty()) jobs[random.nextInt(jobs.size)].cancel() }
                            else -> yield()
                        }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
                        record("op $dice", cause)
                    }
                    tallies.update { it + 1L }
                    driven.update { it + 1L }
                }

                player.prepare(AudioSource.File("/m/quick-first.mp3"))
                val releaseDriver: Int = if (seed % 3L == 0L) 0 else -1
                val drivers: List<Job> = List(DRIVERS) { id: Int ->
                    launch(Dispatchers.Default) {
                        val random = Random(seed * 131 + id)
                        val releaseAt: Int = random.nextInt(150, 500)
                        repeat(OPERATIONS_PER_DRIVER) { index: Int ->
                            if (id == releaseDriver && index == releaseAt) player.release()
                            act(random)
                            // Paced on the event the player publishes, never on the clock: lets loads finish between
                            // operations, so that the storm works on loaded sources too.
                            if (random.nextInt(2) == 1) player.stateFlow.first { it !is PlayerState.Preparing }
                        }
                    }
                }
                val reporters: List<Job> = if (!reports) emptyList() else List(REPORTERS) { id: Int ->
                    launch(Dispatchers.Default) {
                        val random = Random(seed * 977 + id)
                        // Spread over the drivers' operations: a failure report all the time would keep the player in Error.
                        repeat(REPORTS) { report: Int ->
                            driven.first { it >= report * OPERATIONS_PER_REPORT }
                            when (random.nextInt(24)) {
                                0, 1 -> engine.reportCompleted()
                                2 -> engine.reportFailed(IllegalStateException("report $id"))
                                in 3..12 -> engine.reportBuffering(true)
                                else -> engine.reportBuffering(false)
                            }
                            tallies.update { it + 1L }
                        }
                    }
                }
                drivers.joinAll()
                driven.value = Long.MAX_VALUE // a driver cut short must not leave a reporter waiting
                reporters.joinAll()
                prepares.value.joinAll()
                while (engine.loadsInFlight.value > 0) yield()
                // A barrier through the player's own lock: whatever a deferred free left queued has run when these return.
                repeat(2) { player.setMuted(player.isMutedFlow.value) }
                jobScope.cancel()

                val state: PlayerState = player.stateFlow.value
                val position: Long = player.playbackPositionFlow.value
                val full = "$label state=$state position=$position loads=${engine.loadCount.value} releases=${engine.releaseCount.value}"
                assertEquals(emptyList(), thrown.value, "a public call threw; $full")
                assertEquals(emptyList(), engine.violations.value, "engine contract breached by the player; $full")
                assertTrue(engine.maxLoads.value <= 1, "overlapping loads; $full")
                assertTrue(state !is PlayerState.Preparing, "stuck in Preparing; $full")
                assertTrue(player.playbackSpeedFlow.value in player.playbackSpeedRange, "speed flow out of range; $full")
                assertTrue(player.volumeFlow.value in 0f..1f, "volume flow out of range; $full")
                if (state.isPlayable) assertTrue(engine.holding.value, "playable state with nothing loaded; $full")
                if (!state.isPlayable && state !is PlayerState.Error) assertTrue(!engine.holding.value, "$state but the engine holds a source; $full")
                if (!reports && state is PlayerState.Error) assertTrue(!engine.holding.value, "a failed load left a source loaded; $full")
                if (state == PlayerState.Idle) {
                    assertEquals(0L, position, "Idle with a moved playhead; $full")
                    assertTrue(!player.isBufferingFlow.value, "Idle but buffering; $full")
                }
                if (player.isBufferingFlow.value) {
                    assertTrue(state.isPlayable && state !is PlayerState.Completed, "buffering over $state; $full")
                }
                if (!reports) {
                    when (state) {
                        is PlayerState.Playing -> assertTrue(engine.started.value, "Playing over a stopped engine; $full")
                        is PlayerState.Ready, is PlayerState.Paused -> assertTrue(!engine.started.value, "$state over a started engine; $full")
                        else -> Unit
                    }
                }
                if (state is PlayerState.Playing) assertEquals(player.playbackSpeedFlow.value, engine.appliedSpeed.value, "engine speed; $full")
                if (state.isPlayable) {
                    val effective: Float = if (player.isMutedFlow.value) 0f else player.volumeFlow.value
                    assertEquals(effective, engine.appliedVolume.value, "engine volume; $full")
                    assertEquals(player.repeatModeFlow.value == RepeatMode.One, engine.appliedLooping.value, "engine looping; $full")
                }

                // Control by construction, not by which states the storm happened to pass through: after it, the same player
                // still walks through every state.
                if (seed % 3L != 0L) walkThroughEveryState(engine, player, "$full")

                // Teardown: one release, one dispose, nothing loaded, nothing called afterwards (the oracle checks that).
                player.release()
                repeat(2) { player.setMuted(false) }
                val done = "$label after release loads=${engine.loadCount.value} releases=${engine.releaseCount.value}"
                assertEquals(1, engine.disposeCount.value, "dispose exactly once; $done")
                assertTrue(!engine.holding.value, "a source survived release; $done")
                // A prepare that ran after the release reports the released Error (lifecycle rule 4); otherwise rule 5: Idle.
                val after: PlayerState = player.stateFlow.value
                assertTrue(
                    after == PlayerState.Idle || (after is PlayerState.Error && after.cause is AudioPlayerReleasedException),
                    "state after release; $done state=$after",
                )
                assertEquals(emptyList(), engine.violations.value, "engine contract breached at teardown; $done")
            }
        }
    }

    private suspend fun walkThroughEveryState(engine: OracleEngine, player: AudioPlayer, context: String) {
        fun expect(state: String) {
            assertEquals(state, player.stateFlow.value::class.simpleName, "control: after the storm; $context")
        }
        engine.plan = { OracleEngine.LoadPlan(0L, fails = false) }
        player.setRepeatMode(RepeatMode.Off)
        player.unload()
        expect("Idle")
        coroutineScope {
            // Held at the engine's gate, so Preparing is shown until the gate opens, not for as long as a load happens to take.
            val loading: Job = launch(start = CoroutineStart.UNDISPATCHED) {
                player.prepare(AudioSource.File("/m/gated-walk.mp3"))
            }
            player.stateFlow.first { it is PlayerState.Preparing }
            expect("Preparing")
            engine.gate.complete(Unit)
            loading.join()
        }
        expect("Ready")
        player.play()
        expect("Playing")
        player.pause()
        expect("Paused")
        player.play()
        engine.reportCompleted()
        player.setMuted(player.isMutedFlow.value)
        expect("Completed")
        engine.reportFailed(IllegalStateException("walk"))
        player.setMuted(player.isMutedFlow.value)
        expect("Error")
        engine.plan = { OracleEngine.LoadPlan(0L, fails = true) }
        runCatching { player.prepare(AudioSource.File("/m/bad-walk.mp3")) }
        expect("Error")
        player.unload()
        expect("Idle")
    }

    @Test
    fun `eight threads of every operation with abandoned prepares and short deadlines leave a coherent player`() =
        runTest(timeout = HANG_GUARD) {
            val tallies: MutableStateFlow<Long> = MutableStateFlow(0L)
            for (seed in 1L..10L) storm(seed, reports = false, tallies)
            assertEquals(10L * DRIVERS * OPERATIONS_PER_DRIVER, tallies.value, "control: every driver operation ran")
        }

    @Test
    fun `the same storm with two more threads reporting completion failure and stalls from the engine side`() =
        runTest(timeout = HANG_GUARD) {
            val tallies: MutableStateFlow<Long> = MutableStateFlow(0L)
            for (seed in 101L..110L) storm(seed, reports = true, tallies)
            assertEquals(10L * (DRIVERS * OPERATIONS_PER_DRIVER + REPORTERS * REPORTS), tallies.value, "control: every operation ran")
        }

    private companion object {
        const val DRIVERS: Int = 4
        const val OPERATIONS_PER_DRIVER: Int = 600
        const val REPORTERS: Int = 2
        const val REPORTS: Int = 300
        const val OPERATIONS_PER_REPORT: Long = DRIVERS * OPERATIONS_PER_DRIVER.toLong() / REPORTS

        /** Turns a wedged player into a failure that names its seed; never how a healthy run is judged. */
        val SEED_HANG_GUARD = 2.minutes

        /**
         * Only turns a wedged run into a failure: ten real-thread seeds take most of a minute on a loaded Windows
         * machine, which is where the default of `runTest` sits.
         */
        val HANG_GUARD = 10.minutes
    }
}
