package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * A test dispatcher that counts the timers coroutines arm on it: [armed] every `delay` (one per poll tick of a live
 * poller), [liveTimeouts] the `withTimeout` timers that are neither fired nor disposed. A resource counter with a control:
 * a poller that keeps running makes [armed] grow, a deadline that is left behind keeps [liveTimeouts] above zero.
 */
@OptIn(ExperimentalCoroutinesApi::class, InternalCoroutinesApi::class)
internal class CountingDispatcherAdvP4(private val inner: TestDispatcher) : CoroutineDispatcher(), Delay by inner {

    val armed: MutableStateFlow<Int> = MutableStateFlow(0)
    val liveTimeouts: MutableStateFlow<Int> = MutableStateFlow(0)
    val maxLiveTimeouts: MutableStateFlow<Int> = MutableStateFlow(0)

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = inner.isDispatchNeeded(context)

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        inner.dispatch(context, block)
    }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        armed.update { it + 1 }
        inner.scheduleResumeAfterDelay(timeMillis, continuation)
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        liveTimeouts.update { it + 1 }
        maxLiveTimeouts.update { maxOf(it, liveTimeouts.value) }
        val ended: MutableStateFlow<Boolean> = MutableStateFlow(false)
        val end: () -> Unit = { if (ended.compareAndSet(false, true)) liveTimeouts.update { it - 1 } }
        val handle: DisposableHandle = inner.invokeOnTimeout(
            timeMillis,
            Runnable {
                end()
                block.run()
            },
            context,
        )
        return DisposableHandle {
            end()
            handle.dispose()
        }
    }
}

/**
 * Unit P round 4, `resource-starvation`: counted resources over a thousand load/play/unload/release cycles, each count
 * with a control that proves it can fail.
 *
 * Contract sentences: `AudioPlayer` lifecycle rule 1 "[release] ... cancels the position-polling coroutine", the guide's
 * "polling stops entirely whenever the state is not `Playing`, so a paused player costs nothing", `unload`
 * "stops polling", `prepare` "A load is bounded by `AudioPlayerConfig.loadTimeout` ... the engine's load is cancelled,
 * nothing stays loaded" and "`Duration.INFINITE` ... starts no timer", "The player never runs two loads on one engine at
 * once", and `PlaybackEngine.release`/`dispose` ("exactly once, last").
 */
class AudioPlayerLeakCyclesAdvP4Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/a.mp3")

    private class Rig(
        val engine: RecordingPlaybackEngine,
        val playerTimers: CountingDispatcherAdvP4,
        val callerTimers: CountingDispatcherAdvP4,
        val parent: CompletableJob,
        val callers: CoroutineScope,
        val player: AudioPlayer,
    )

    private fun TestScope.rig(config: AudioPlayerConfig): Rig {
        val engine = RecordingPlaybackEngine()
        val playerTimers = CountingDispatcherAdvP4(StandardTestDispatcher(testScheduler))
        val callerTimers = CountingDispatcherAdvP4(StandardTestDispatcher(testScheduler))
        val parent: CompletableJob = SupervisorJob()
        return Rig(
            engine = engine,
            playerTimers = playerTimers,
            callerTimers = callerTimers,
            parent = parent,
            callers = CoroutineScope(parent + callerTimers),
            player = createAudioPlayer(engine, config, playerTimers),
        )
    }

    /** Nothing may be armed, loading, or parented once the state is not `Playing` and the callers are done. */
    private suspend fun TestScope.assertQuiet(rig: Rig, label: String) {
        runCurrent()
        val before: Int = rig.playerTimers.armed.value
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(before, rig.playerTimers.armed.value, "$label: the poller kept ticking in state ${rig.player.stateFlow.value}")
        assertEquals(0, rig.callerTimers.liveTimeouts.value, "$label: a load deadline was left armed")
        assertEquals(0, rig.engine.activeLoads, "$label: a load still runs on the engine")
        assertEquals(0, rig.parent.children.count(), "$label: a caller is still parented (a load job that never completed)")
        assertTrue(rig.player.stateFlow.value !is PlayerState.Playing, "$label: the rest state must not be Playing")
    }

    @Test
    fun `a thousand mixed cycles leave no timer no load no poller and no child job`() = runTest(timeout = 300.seconds) {
        val seed = 20_261_127L
        val rig: Rig = rig(AudioPlayerConfig(positionUpdateIntervalMs = 100L, loadTimeout = 5.seconds))
        val engine: RecordingPlaybackEngine = rig.engine
        val player: AudioPlayer = rig.player
        val timeouts = MutableStateFlow(0)
        val controlsLoad = MutableStateFlow(false)
        val kinds = MutableStateFlow(emptySet<Int>())

        for (i in 0 until 1_000) {
            val random = Random(seed + i)
            val kind: Int = i % 10
            kinds.update { it + kind }
            val label = "seed $seed cycle $i kind $kind"
            engine.loadFailure = null
            engine.loadDelayMs = 0L
            engine.unwindDelayMs = 0L
            when (kind) {
                0 -> {
                    engine.loadDelayMs = random.nextLong(0L, 50L)
                    val job: Job = rig.callers.launch { player.prepare(source) }
                    runCurrent()
                    advanceTimeBy(60L)
                    runCurrent()
                    assertTrue(job.isCompleted, "$label: prepare did not return")
                    assertIs<PlayerState.Ready>(player.stateFlow.value, label)
                    player.play()
                    val before: Int = rig.playerTimers.armed.value
                    advanceTimeBy(250L)
                    assertTrue(rig.playerTimers.armed.value > before, "$label: control, a playing player must tick")
                    player.pause()
                    assertQuiet(rig, "$label paused")
                    player.play()
                    advanceTimeBy(250L)
                    engine.listener?.onCompleted()
                    assertIs<PlayerState.Completed>(player.stateFlow.value, label)
                    assertQuiet(rig, "$label completed")
                    player.replay()
                    advanceTimeBy(150L)
                    player.stop()
                    assertQuiet(rig, "$label stopped")
                }
                1 -> {
                    engine.loadFailure = IllegalStateException("cycle $i")
                    val job: Job = rig.callers.launch { player.prepare(source) }
                    runCurrent()
                    assertTrue(job.isCompleted, "$label: a failed prepare did not return")
                    assertIs<PlayerState.Error>(player.stateFlow.value, label)
                    assertQuiet(rig, "$label failed load")
                    engine.loadFailure = null
                    val retry: Job = rig.callers.launch { player.prepare(source) }
                    runCurrent()
                    assertTrue(retry.isCompleted, label)
                    player.play()
                    advanceTimeBy(200L)
                    engine.listener?.onFailed(IllegalStateException("mid-track $i"))
                    assertIs<PlayerState.Error>(player.stateFlow.value, label)
                    assertQuiet(rig, "$label failed playback")
                }
                2 -> {
                    engine.loadDelayMs = Long.MAX_VALUE
                    val job: Job = rig.callers.launch { player.prepare(source) }
                    runCurrent()
                    assertEquals(1, rig.callerTimers.liveTimeouts.value, "$label: control, the deadline must be armed while loading")
                    controlsLoad.value = true
                    advanceTimeBy(4_999L)
                    assertEquals(PlayerState.Preparing, player.stateFlow.value, label)
                    advanceTimeBy(1L)
                    runCurrent()
                    assertTrue(job.isCompleted, label)
                    val state: PlayerState = player.stateFlow.value
                    assertIs<PlayerState.Error>(state, label)
                    assertIs<AudioPlayerLoadTimeoutException>(state.cause, label)
                    timeouts.update { it + 1 }
                    assertQuiet(rig, "$label timeout")
                }
                3 -> {
                    engine.loadDelayMs = 1_000L
                    val job: Job = rig.callers.launch { player.prepare(source) }
                    runCurrent()
                    assertEquals(PlayerState.Preparing, player.stateFlow.value, label)
                    assertTrue(rig.parent.children.count() > 0, "$label: control, the caller must be a child while loading")
                    job.cancel()
                    runCurrent()
                    assertEquals(PlayerState.Idle, player.stateFlow.value, label)
                    assertQuiet(rig, "$label cancelled")
                }
                4 -> {
                    engine.loadDelayMs = 1_000L
                    val first: Job = rig.callers.launch { player.prepare(source) }
                    runCurrent()
                    val second: Job = rig.callers.launch { player.prepare(source) }
                    runCurrent()
                    advanceTimeBy(1_100L)
                    runCurrent()
                    assertTrue(first.isCompleted && second.isCompleted, "$label: a replaced or replacing prepare did not return")
                    assertIs<PlayerState.Ready>(player.stateFlow.value, label)
                    assertQuiet(rig, "$label superseded")
                }
                5 -> {
                    engine.loadDelayMs = 1_000L
                    val job: Job = rig.callers.launch { player.prepare(source) }
                    runCurrent()
                    player.unload()
                    runCurrent()
                    assertTrue(job.isCompleted, "$label: an unloaded prepare did not return")
                    assertEquals(PlayerState.Idle, player.stateFlow.value, label)
                    assertQuiet(rig, "$label unloaded mid-load")
                }
                6 -> {
                    val job: Job = rig.callers.launch { player.prepare(source) }
                    runCurrent()
                    assertTrue(job.isCompleted, label)
                    player.setRepeatMode(RepeatMode.One)
                    player.play()
                    engine.listener?.onCompleted()
                    assertIs<PlayerState.Playing>(player.stateFlow.value, "$label: under One the end restarts, it never completes")
                    val before: Int = rig.playerTimers.armed.value
                    advanceTimeBy(250L)
                    assertTrue(rig.playerTimers.armed.value > before, "$label: control, the restarted source must poll again")
                    player.setRepeatMode(RepeatMode.Off)
                    player.pause()
                    assertQuiet(rig, "$label repeat one paused")
                }
                8 -> {
                    val job: Job = rig.callers.launch { player.prepare(source) }
                    runCurrent()
                    assertTrue(job.isCompleted, label)
                    player.play()
                    advanceTimeBy(250L)
                    assertIs<PlayerState.Playing>(player.stateFlow.value, label)
                    // unload straight from Playing: the poller must go with the source
                    player.unload()
                    assertQuiet(rig, "$label unloaded while playing")
                }
                9 -> {
                    val job: Job = rig.callers.launch { player.prepare(source) }
                    runCurrent()
                    player.play()
                    advanceTimeBy(150L)
                    assertIs<PlayerState.Playing>(player.stateFlow.value, label)
                    // a new prepare straight from Playing: the poller must stop with the old source
                    engine.loadDelayMs = 200L
                    val again: Job = rig.callers.launch { player.prepare(source) }
                    runCurrent()
                    assertEquals(PlayerState.Preparing, player.stateFlow.value, label)
                    advanceTimeBy(300L)
                    runCurrent()
                    assertTrue(job.isCompleted && again.isCompleted, label)
                    assertIs<PlayerState.Ready>(player.stateFlow.value, label)
                    assertQuiet(rig, "$label prepared over a playing source")
                }
                else -> {
                    engine.loadDelayMs = 1_000L
                    engine.unwindDelayMs = 300L
                    val job: Job = rig.callers.launch { player.prepare(source) }
                    runCurrent()
                    advanceTimeBy(100L)
                    job.cancel()
                    runCurrent()
                    advanceTimeBy(500L)
                    runCurrent()
                    assertTrue(job.isCompleted, "$label: the cancelled caller never returned from a slow unwind")
                    assertEquals(PlayerState.Idle, player.stateFlow.value, label)
                    assertQuiet(rig, "$label slow unwind")
                }
            }
            engine.unwindDelayMs = 0L
            player.unload()
            assertQuiet(rig, "$label after unload")
            assertEquals(PlayerState.Idle, player.stateFlow.value, label)
            assertEquals(0L, player.playbackPositionFlow.value, label)
        }

        assertEquals((0 until 10).toSet(), kinds.value, "control: every cycle kind ran")
        assertEquals(100, timeouts.value, "control: every timeout cycle ended in the timeout error")
        assertTrue(controlsLoad.value && rig.callerTimers.maxLiveTimeouts.value >= 1, "control: a deadline timer was seen alive")
        assertTrue(rig.playerTimers.armed.value > 1_000, "control: pollers ticked (${rig.playerTimers.armed.value} timers armed)")
        assertEquals(1, engine.maxConcurrentLoads, "never two loads on one engine")
        assertEquals(0, engine.releasesDuringLoad, "never a release under a running load")
        assertTrue(engine.releaseCount >= engine.loadedSources.size, "every load that reached the engine was freed")

        player.release()
        assertQuiet(rig, "after the final release")
        assertEquals(1, engine.disposeCount, "dispose exactly once")
        assertNull(engine.listener, "the listener was detached")
    }

    @Test
    fun `a thousand players released in every state leave nothing ticking and every engine detached`() = runTest(timeout = 300.seconds) {
        val seed = 20_261_128L
        val playerTimers = CountingDispatcherAdvP4(StandardTestDispatcher(testScheduler))
        val callerTimers = CountingDispatcherAdvP4(StandardTestDispatcher(testScheduler))
        val parent: CompletableJob = SupervisorJob()
        val callers = CoroutineScope(parent + callerTimers)
        val engines = mutableListOf<RecordingPlaybackEngine>()
        val states = MutableStateFlow(emptySet<String>())

        for (i in 0 until 1_000) {
            val random = Random(seed + i)
            val engine = RecordingPlaybackEngine()
            engines += engine
            val config = AudioPlayerConfig(positionUpdateIntervalMs = 50L, loadTimeout = 3.seconds)
            val player: AudioPlayer = createAudioPlayer(engine, config, playerTimers)
            val label = "seed $seed player $i"
            val variant: Int = random.nextInt(6)
            engine.loadDelayMs = if (variant == 5) 500L else 0L
            val job: Job = callers.launch { player.prepare(source) }
            runCurrent()
            if (variant != 5) {
                assertTrue(job.isCompleted, label)
                if (variant >= 1) player.play()
                advanceTimeBy(random.nextLong(60L, 400L))
                if (variant == 2) player.pause()
                if (variant == 3) engine.listener?.onCompleted()
                if (variant == 4) engine.listener?.onFailed(IllegalStateException("late $i"))
            } else {
                advanceTimeBy(random.nextLong(10L, 300L))
            }
            states.update { it + player.stateFlow.value::class.simpleName.orEmpty() }
            player.release()
            runCurrent()
            assertEquals(PlayerState.Idle, player.stateFlow.value, label)
            assertEquals(1, engine.disposeCount, "$label: dispose exactly once")
            assertNull(engine.listener, "$label: the engine still holds the released player as its listener")
            assertEquals(0, engine.activeLoads, "$label: a load is still running after release")
            assertTrue(job.isCompleted, "$label: the caller of a released prepare never returned")
            if (i % 50 == 0 || i == 999) {
                val before: Int = playerTimers.armed.value
                advanceTimeBy(500L)
                runCurrent()
                assertEquals(before, playerTimers.armed.value, "$label: some released player still ticks")
                assertEquals(0, callerTimers.liveTimeouts.value, "$label: a deadline outlived its player")
                assertEquals(0, parent.children.count(), "$label: a caller is still parented")
            }
        }
        assertTrue(playerTimers.armed.value >= 500, "control: playing players ticked (${playerTimers.armed.value})")
        assertTrue(
            states.value.containsAll(setOf("Playing", "Paused", "Completed", "Error", "Ready", "Preparing")),
            "control: players were released in every state, saw ${states.value}",
        )
        assertTrue(engines.all { it.releaseCount >= 1 }, "every engine was released at least once")
    }
}
