package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Unit P round 3, `concurrency-storm`: the load deadline, a caller's cancellation, a superseding prepare, `unload` and
 * `release` all landing in the same millisecond on real threads (PLAN D5), and `release` landing while the deferred free of
 * an abandoned load is pending (PLAN G3).
 *
 * Contract sentences: `AudioPlayerLoadTimeoutException` "is not a CancellationException" and is what a timed-out `prepare`
 * leaves as `Error`; "a load that did not finish leaves nothing loaded"; `PlaybackEngine.dispose` "Called exactly once, from
 * `AudioPlayer.release()`, after the last [release] (which may itself be deferred until an abandoned load unwinds); nothing is
 * called afterwards"; "The player never runs two loads on one engine at once".
 */
class AudioPlayerLoadRaceAdvP3Test {

    private suspend fun jitter(random: Random) {
        repeat(random.nextInt(0, 30)) { yield() }
    }

    private suspend fun barrier(player: AudioPlayer, engine: OracleEngine) {
        while (engine.loadsInFlight.value > 0) yield()
        repeat(2) { player.setMuted(player.isMutedFlow.value) }
    }

    @Test
    fun `deadline cancellation supersession unload and release in the same millisecond leave a coherent player`() = runTest {
        val seed = 20_261_127L
        val outcomes: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())
        withContext(Dispatchers.Default) {
            withTimeout(120.seconds) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                for (iteration in 0 until 480) {
                    val variant: Int = iteration % 4
                    val random = Random(seed + iteration)
                    val engine = OracleEngine()
                    engine.plan = { path: String -> OracleEngine.LoadPlan(if (path.contains("quick")) 0L else 2L) }
                    val player: AudioPlayer = createAudioPlayer(
                        engine,
                        AudioPlayerConfig(positionUpdateIntervalMs = 1L, loadTimeout = 2.milliseconds),
                        Dispatchers.Default,
                    )
                    val label = "seed $seed iteration $iteration variant $variant"
                    val thrown: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
                    val cancelled: MutableStateFlow<Boolean> = MutableStateFlow(false)
                    val first: Job = scope.launch {
                        try {
                            player.prepare(AudioSource.File("/m/first.mp3"))
                        } catch (cancellation: CancellationException) {
                            cancelled.value = true
                            throw cancellation
                        } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
                            thrown.update { it + "$cause" }
                        }
                    }
                    val actor: Job = scope.launch {
                        delay(random.nextLong(0L, 4L))
                        jitter(random)
                        when (variant) {
                            0 -> first.cancel()
                            1 -> player.prepare(AudioSource.File("/m/quick-second.mp3"))
                            2 -> player.unload()
                            else -> player.release()
                        }
                    }
                    joinAll(first, actor)
                    barrier(player, engine)
                    val state: PlayerState = player.stateFlow.value
                    val full = "$label state=$state loads=${engine.loadCount.value} releases=${engine.releaseCount.value} cancelled=${cancelled.value}"
                    outcomes.update { it + "$variant:${state::class.simpleName}${if (cancelled.value) "+cancelled" else ""}" }
                    assertEquals(emptyList(), thrown.value, "prepare threw something that is not a cancellation; $full")
                    assertEquals(emptyList(), engine.violations.value, "engine contract breached; $full")
                    assertTrue(engine.maxLoads.value <= 1, "overlapping loads; $full")
                    assertTrue(state !is PlayerState.Preparing, "stuck in Preparing; $full")
                    if (state is PlayerState.Error && state.cause !is AudioPlayerReleasedException) {
                        assertTrue(state.cause is AudioPlayerLoadTimeoutException, "unexpected error cause ${state.cause}; $full")
                        assertTrue(state.cause !is CancellationException, "timeout surfaced as a cancellation; $full")
                    }
                    if (variant != 3) assertEquals(state is PlayerState.Ready, engine.holding.value, "holding vs state; $full")
                    if (cancelled.value) assertEquals(PlayerState.Idle, state, "a cancelled prepare must settle on Idle; $full")
                    if (state == PlayerState.Idle) assertTrue(!engine.holding.value, "Idle with a source loaded; $full")
                    player.release()
                    barrier(player, engine)
                    assertEquals(1, engine.disposeCount.value, "dispose exactly once; $full")
                    assertTrue(!engine.holding.value, "a source survived release; $full")
                    assertEquals(emptyList(), engine.violations.value, "engine contract breached at teardown; $full")
                }
                scope.cancel()
            }
        }
        // Controls: the race really lands both ways, not always on one side.
        val seen: Set<String> = outcomes.value
        assertTrue(seen.size >= 4, "control: too few distinct outcomes, saw $seen")
        assertTrue(seen.any { it.startsWith("0:") && it.endsWith("+cancelled") }, "control: no cancelled prepare, saw $seen")
        assertTrue(seen.any { it.startsWith("0:Ready") || it.startsWith("0:Error") }, "control: cancel never came late, saw $seen")
    }

    @Test
    fun `release unload and prepares racing the deferred free of a held open load dispose exactly once`() = runTest {
        val seed = 20_261_128L
        val states: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())
        withContext(Dispatchers.Default) {
            withTimeout(120.seconds) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                for (iteration in 0 until 1200) {
                    val random = Random(seed + iteration)
                    val withRelease: Boolean = iteration % 2 == 0
                    val engine = OracleEngine()
                    engine.plan = { OracleEngine.LoadPlan(0L) }
                    val player: AudioPlayer = createAudioPlayer(
                        engine,
                        AudioPlayerConfig(positionUpdateIntervalMs = 1L, loadTimeout = 5.seconds),
                        Dispatchers.Default,
                    )
                    val label = "seed $seed iteration $iteration withRelease=$withRelease"
                    val thrown: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
                    val l1: Job = scope.launch {
                        try {
                            player.prepare(AudioSource.File("/m/gated-1.mp3"))
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
                            thrown.update { it + "$cause" }
                        }
                    }
                    // The first load is open on the engine (held by the gate) before anything races.
                    while (engine.loadsInFlight.value == 0) yield()
                    val go = CompletableDeferred<Unit>()
                    val actions: MutableList<suspend () -> Unit> = mutableListOf(
                        { player.unload() },
                        { player.prepare(AudioSource.File("/m/quick-a.mp3")) },
                        { player.prepare(AudioSource.File("/m/quick-b.mp3")) },
                        { engine.gate.complete(Unit) },
                    )
                    if (withRelease) {
                        actions += { player.release() }
                        actions += { player.release() }
                    }
                    // A seeded order of launch, and a seeded spin before each: threads race for the lock.
                    val order: List<Int> = actions.indices.sortedBy { random.nextInt(1000) }
                    val racers: List<Job> = order.map { index: Int ->
                        val spin: Int = random.nextInt(0, 40)
                        scope.launch {
                            go.await()
                            repeat(spin) { yield() }
                            try {
                                actions[index]()
                            } catch (cancellation: CancellationException) {
                                throw cancellation
                            } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
                                thrown.update { it + "$cause" }
                            }
                        }
                    }
                    go.complete(Unit)
                    racers.joinAll()
                    l1.join()
                    barrier(player, engine)
                    val state: PlayerState = player.stateFlow.value
                    states.update { it + "$withRelease:${state::class.simpleName}" }
                    val full = "$label state=$state loads=${engine.loadCount.value} releases=${engine.releaseCount.value} order=$order"
                    assertEquals(emptyList(), thrown.value, "an operation threw; $full")
                    assertEquals(emptyList(), engine.violations.value, "engine contract breached; $full")
                    assertTrue(engine.maxLoads.value <= 1, "overlapping loads; $full")
                    assertTrue(state !is PlayerState.Preparing, "stuck in Preparing; $full")
                    assertEquals(state is PlayerState.Ready, engine.holding.value, "holding vs state; $full")
                    if (withRelease) {
                        assertEquals(1, engine.disposeCount.value, "dispose exactly once after release; $full")
                        assertTrue(!engine.holding.value, "a source survived release; $full")
                        assertTrue(
                            state == PlayerState.Idle || (state is PlayerState.Error && state.cause is AudioPlayerReleasedException),
                            "state after release; $full",
                        )
                    } else {
                        assertEquals(0, engine.disposeCount.value, "dispose without release; $full")
                    }
                    player.release()
                    barrier(player, engine)
                    assertEquals(1, engine.disposeCount.value, "dispose exactly once; $full")
                    assertTrue(!engine.holding.value, "a source survived release; $full")
                    assertEquals(emptyList(), engine.violations.value, "engine contract breached at teardown; $full")
                }
                scope.cancel()
            }
        }
        assertTrue(states.value.any { it == "false:Ready" } && states.value.any { it == "false:Idle" }, "control: unload and prepare both won, saw ${states.value}")
    }

    @Test
    fun `a caller cancelled in the instant its load completes leaves nothing loaded`() = runTest {
        val seed = 20_261_133L
        val outcomes: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())
        withContext(Dispatchers.Default) {
            withTimeout(120.seconds) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                for (iteration in 0 until 1500) {
                    val random = Random(seed + iteration)
                    val engine = OracleEngine()
                    engine.plan = { OracleEngine.LoadPlan(0L) }
                    val player: AudioPlayer = createAudioPlayer(
                        engine,
                        AudioPlayerConfig(positionUpdateIntervalMs = 1L, loadTimeout = 5.seconds),
                        Dispatchers.Default,
                    )
                    val cancelled: MutableStateFlow<Boolean> = MutableStateFlow(false)
                    val first: Job = scope.launch {
                        try {
                            player.prepare(AudioSource.File("/m/gated-1.mp3"))
                        } catch (cancellation: CancellationException) {
                            cancelled.value = true
                            throw cancellation
                        }
                    }
                    while (engine.loadsInFlight.value == 0) yield()
                    val go = CompletableDeferred<Unit>()
                    val finisher: Job = scope.launch {
                        go.await()
                        repeat(random.nextInt(0, 30)) { yield() }
                        engine.gate.complete(Unit)
                    }
                    val canceller: Job = scope.launch {
                        go.await()
                        repeat(random.nextInt(0, 30)) { yield() }
                        first.cancel()
                    }
                    go.complete(Unit)
                    joinAll(first, finisher, canceller)
                    barrier(player, engine)
                    val state: PlayerState = player.stateFlow.value
                    val full = "seed $seed iteration $iteration state=$state cancelled=${cancelled.value} loads=${engine.loadCount.value} releases=${engine.releaseCount.value}"
                    outcomes.update { it + "${state::class.simpleName}${if (cancelled.value) "+cancelled" else ""}" }
                    assertEquals(emptyList(), engine.violations.value, "engine contract breached; $full")
                    assertTrue(state == PlayerState.Idle || state is PlayerState.Ready, "unexpected state; $full")
                    if (cancelled.value) assertEquals(PlayerState.Idle, state, "a cancelled prepare must settle on Idle; $full")
                    assertEquals(state is PlayerState.Ready, engine.holding.value, "a cancelled load left a source loaded (or Ready lost it); $full")
                    player.release()
                    barrier(player, engine)
                    assertEquals(1, engine.disposeCount.value, "dispose exactly once; $full")
                }
                scope.cancel()
            }
        }
        assertTrue(outcomes.value.contains("Idle+cancelled") && outcomes.value.contains("Ready"), "control: the race lands on both sides, saw ${outcomes.value}")
    }
}
