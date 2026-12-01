package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 5: a seeded walk over every public call and every engine report, checking after each step the invariants the
 * KDoc states in one place: `playbackPositionFlow` "is `0` in Idle", `isBufferingFlow` "false whenever no source is loaded",
 * "polling stops entirely whenever the state is not `Playing`" (docs 03-guide), and "the state never says `Playing` over a
 * paused engine or `Ready` over a started one" (docs 04-api-reference), and the engine contract the player owes ("nothing is
 * called afterwards" after `dispose`, no transport call while nothing is loaded).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerEntryCancelWalkSuspectAdvP5Test {

    /** A model engine: [running] follows start/pause/release/completion, [holding] follows load/release. */
    private class ModelEngine(var duration: Long) : PlaybackEngine {
        var sink: PlaybackEngineListener? = null
        var running: Boolean = false
        var holding: Boolean = false
        var position: Long = 0L
        var disposed: Boolean = false
        var disposeCount: Int = 0
        var loadDelayMs: Long = 0L
        var failLoad: Boolean = false
        val violations: MutableList<String> = mutableListOf()

        private fun transport(name: String) {
            if (disposed) violations += "$name after dispose"
            if (!holding) violations += "$name while nothing is loaded"
        }

        override fun setListener(listener: PlaybackEngineListener?) {
            this.sink = listener
        }

        override suspend fun load(source: AudioSource) {
            if (disposed) violations += "load after dispose"
            running = false
            holding = false
            position = 0L
            try {
                if (loadDelayMs > 0L) delay(loadDelayMs)
            } catch (cancellation: CancellationException) {
                throw cancellation
            }
            if (failLoad) throw IllegalStateException("model load failure")
            holding = true
        }

        override fun start() {
            transport("start")
            running = true
        }

        override fun pause() {
            transport("pause")
            running = false
        }

        override fun seekTo(positionMs: Long) {
            transport("seekTo")
            position = if (duration > 0L) minOf(positionMs, duration) else positionMs
        }

        override fun setSpeed(speed: Float) = transport("setSpeed")

        override fun setVolume(volume: Float) = transport("setVolume")

        override fun setLooping(looping: Boolean) = transport("setLooping")

        override fun durationMs(): Long = duration

        override fun positionMs(): Long = position

        override fun release() {
            if (disposed) violations += "release after dispose"
            running = false
            holding = false
            position = 0L
        }

        override fun dispose() {
            disposeCount++
            disposed = true
        }
    }

    private fun walk(seed: Int, cancelAtEntry: Boolean, scope: TestScope) = with(scope) {
        val random = Random(seed)
        val engine = ModelEngine(duration = if (seed % 5 == 0) 0L else 10_000L)
        val timers = CountingDispatcherAdvP4(StandardTestDispatcher(testScheduler))
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = 5.seconds), timers)
        val callers: MutableList<Job> = mutableListOf()
        val log: MutableList<String> = mutableListOf()
        var states = 0
        try {
            for (step in 0 until 60) {
                val op: Int = random.nextInt(if (cancelAtEntry) 26 else 25)
                val src = AudioSource.Remote("https://example.test/${random.nextInt(4)}.mp3")
                val name: String
                when (op) {
                    0, 1 -> { name = "prepare"; engine.failLoad = false; engine.loadDelayMs = 0L; launch { player.prepare(src) }.also { callers += it } }
                    2 -> { name = "prepareFails"; engine.failLoad = true; engine.loadDelayMs = 0L; launch { player.prepare(src) }.also { callers += it } }
                    3 -> { name = "prepareSlow"; engine.failLoad = false; engine.loadDelayMs = random.nextLong(100L, 8_000L); launch { player.prepare(src) }.also { callers += it } }
                    4, 5, 6 -> { name = "play"; player.play() }
                    7 -> { name = "pause"; player.pause() }
                    8 -> { name = "stop"; player.stop() }
                    9 -> { name = "seekTo"; player.seekTo(random.nextLong(-50L, 12_000L)) }
                    10 -> { name = "seekFwd"; player.seekForward(random.nextLong(0L, 8_000L)) }
                    11 -> { name = "seekBack"; player.seekBackward(random.nextLong(0L, 8_000L)) }
                    12 -> { name = "replay"; player.replay() }
                    13 -> { name = "unload"; player.unload() }
                    14, 15 -> {
                        name = "complete"
                        if (engine.holding) {
                            if (engine.duration > 0L) engine.position = engine.duration
                            engine.running = false
                            engine.sink?.onCompleted()
                        }
                    }
                    16 -> { name = "failPlayback"; if (engine.holding) { engine.running = false; engine.sink?.onFailed(IllegalStateException("late")) } }
                    17 -> { name = "stall"; engine.sink?.onBufferingChanged(random.nextBoolean()) }
                    18 -> { name = "repeat"; player.setRepeatMode(if (random.nextBoolean()) RepeatMode.One else RepeatMode.Off) }
                    19 -> { name = "speed"; player.setPlaybackSpeed(random.nextFloat() * 4f) }
                    20 -> { name = "volume"; player.setVolume(random.nextFloat()); player.setMuted(random.nextBoolean()) }
                    21 -> { name = "time"; advanceTimeBy(random.nextLong(10L, 6_000L)) }
                    22 -> { name = "cancelCaller"; callers.randomOrNull(random)?.cancel() }
                    23 -> { name = "advance"; if (engine.holding && engine.running) engine.position = minOf(engine.position + random.nextLong(0L, 3_000L), if (engine.duration > 0L) engine.duration else Long.MAX_VALUE / 4) }
                    24 -> { name = "supersede"; engine.failLoad = false; engine.loadDelayMs = 300L; launch { player.prepare(src) }.also { callers += it }; runCurrent(); engine.loadDelayMs = 0L; launch { player.prepare(src) }.also { callers += it } }
                    else -> {
                        name = "cancelAtEntry"
                        engine.failLoad = false
                        engine.loadDelayMs = 0L
                        val caller = launch(start = CoroutineStart.ATOMIC) { player.prepare(src) }
                        callers += caller
                        caller.cancel()
                    }
                }
                runCurrent()
                // Let every load settle, then look: the invariants are about a player at rest.
                while (callers.any { it.isActive } && testScheduler.currentTime < 10_000_000L) {
                    val before: Long = testScheduler.currentTime
                    advanceTimeBy(1_000L)
                    runCurrent()
                    if (testScheduler.currentTime == before) break
                    if (player.stateFlow.value !is PlayerState.Preparing) break
                }
                val state: PlayerState = player.stateFlow.value
                states++
                val ctx = "seed $seed step $step ($name) state $state; trail ${log.takeLast(8)}"
                log += "$name->${state::class.simpleName}"
                if (state is PlayerState.Preparing) continue
                if (state is PlayerState.Idle) {
                    assertEquals(0L, player.playbackPositionFlow.value, "Idle with a playhead: $ctx")
                }
                if (state is PlayerState.Idle || state is PlayerState.Completed || state is PlayerState.Error) {
                    assertTrue(!player.isBufferingFlow.value, "buffering with no source or at the end: $ctx")
                }
                if (state is PlayerState.Playing) {
                    assertTrue(engine.running, "Playing over a stopped engine: $ctx")
                } else if (state is PlayerState.Ready || state is PlayerState.Paused || state is PlayerState.Idle) {
                    assertTrue(!engine.running, "$state over a running engine: $ctx")
                }
                val armedBefore: Int = timers.armed.value
                advanceTimeBy(500L)
                runCurrent()
                val moved: Int = timers.armed.value - armedBefore
                if (state is PlayerState.Playing) {
                    assertTrue(moved > 0, "Playing without a poll: $ctx")
                } else {
                    assertEquals(0, moved, "poll ticking in $state: $ctx")
                }
                if (engine.violations.isNotEmpty()) throw AssertionError("engine contract: ${engine.violations.first()}: $ctx")
            }
            assertTrue(states > 0)
        } finally {
            callers.forEach { it.cancel() }
            runCurrent()
            player.release()
            runCurrent()
        }
        assertTrue(engine.disposeCount == 1, "seed $seed: dispose ran ${engine.disposeCount} times")
        assertTrue(engine.violations.isEmpty(), "seed $seed: engine contract: ${engine.violations.firstOrNull()}")
    }

    @Test
    fun `the invariants hold along a seeded walk with callers cancelled at entry`() = runTest(timeout = 300.seconds) {
        for (seed in 1..150) walk(seed, cancelAtEntry = true, scope = this)
    }
}
