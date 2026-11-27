package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 2, own attack on the shared re-entrancy fix: unconfined collectors on EVERY public flow answer a change
 * with a random player call (transport, settings, `unload`, `release`, a `prepare` of their own, a caller cancellation,
 * an engine report), up to a budget per step, so calls nest inside calls nested inside writes (`AudioPlayer` threading:
 * "none of them can overwrite a state another one just wrote"; PLAN 10.6). After every step, once everything has
 * settled, the invariants the KDoc states must hold: `Playing` only over a started engine, `Ready`/`Paused` never over
 * a running one, `Idle` is position `0` without a stall, `Paused` and `Completed` carry the playhead the flow reports,
 * the settings reach a loaded engine, one load at a time, and the poll runs exactly while `Playing`.
 * The seed is in every failure message. End reports follow [PlaybackEngine]'s rule: only for a playhead at the end.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerEngineFuzzAdvP2FixTest {

    private class SoundEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var running: Boolean = false

        /** A hostile engine: runs after every call it answers, and may call the player from inside it. */
        var inside: (() -> Unit)? = null

        override fun positionMs(): Long = inner.positionMs().also { inside?.invoke() }
        override fun durationMs(): Long = inner.durationMs().also { inside?.invoke() }
        private var inSeek: Boolean = false
        override fun seekTo(positionMs: Long) {
            inner.seekTo(positionMs)
            inSeek = true
            try { inside?.invoke() } finally { inSeek = false }
        }
        override fun setSpeed(speed: Float) { inner.setSpeed(speed); inside?.invoke() }
        override fun setVolume(volume: Float) { inner.setVolume(volume); inside?.invoke() }
        override fun setLooping(looping: Boolean) { inner.setLooping(looping); inside?.invoke() }

        override fun start() {
            running = true
            inner.start()
            inside?.invoke()
        }

        override fun pause() {
            running = false
            inner.pause()
            inside?.invoke()
        }

        override fun release() {
            running = false
            inner.release()
            inside?.invoke()
        }

        /** Reports an end if [PlaybackEngine]'s rule allows one now, and says whether it did. */
        fun reportEnd(): Boolean {
            // An end only for a playhead at the end: played there while started, a late one sitting at the end, or a seek
            // that landed on it (reported from inside that seek).
            val atEnd: Boolean = inner.duration > 0L && inner.position >= inner.duration
            if (if (inSeek) !atEnd else !(running || atEnd)) return false
            inner.position = inner.duration
            running = false
            inner.listener?.onCompleted()
            return true
        }
    }

    private class Tally {
        var reactions: Int = 0
        var nestedPrepares: Int = 0
        var nestedUnloads: Int = 0
        var nestedReleases: Int = 0
        var nestedCancels: Int = 0
        var reports: Int = 0
        var ends: Int = 0
        val seen: MutableMap<String, Int> = mutableMapOf()
    }

    private fun check(player: AudioPlayer, engine: SoundEngine, label: String) {
        val inner: RecordingPlaybackEngine = engine.inner
        assertEquals(0, inner.releasesDuringLoad, "$label: engine freed under a load")
        assertTrue(inner.maxConcurrentLoads <= 1, "$label: overlapping loads")
        val state: PlayerState = player.stateFlow.value
        val position: Long = player.playbackPositionFlow.value
        when (state) {
            is PlayerState.Playing -> assertEquals(true, engine.running, "$label: Playing over a stopped engine")
            is PlayerState.Ready, is PlayerState.Paused -> assertEquals(false, engine.running, "$label: $state over a running engine")
            PlayerState.Idle -> {
                assertEquals(0L, position, "$label: Idle with position $position")
                assertEquals(false, player.isBufferingFlow.value, "$label: Idle but buffering")
            }
            else -> Unit
        }
        if (state is PlayerState.Completed) {
            assertEquals(state.duration, position, "$label: Completed(${state.duration}) with position flow $position")
            assertEquals(false, player.isBufferingFlow.value, "$label: Completed but buffering")
        }
        if (state is PlayerState.Paused) {
            assertEquals(state.currentPosition, position, "$label: Paused position vs flow")
            assertEquals(state.currentPosition, inner.position, "$label: Paused position vs engine")
        }
        if (state.isPlayable) {
            val effective: Float = if (player.isMutedFlow.value) 0f else player.volumeFlow.value
            assertEquals(effective, inner.appliedVolume, "$label: engine volume")
            assertEquals(player.repeatModeFlow.value == RepeatMode.One, inner.appliedLooping, "$label: engine looping")
        }
        if (state is PlayerState.Playing) assertEquals(player.playbackSpeedFlow.value, inner.appliedSpeed, "$label: engine speed while playing")
    }

    @Test
    fun `collectors on every flow calling the player never leave a disagreement`() = fuzz(engineReenters = false)

    @Test
    fun `an engine calling the player from inside its own calls never leaves a disagreement`() = fuzz(engineReenters = true)

    private fun fuzz(engineReenters: Boolean) {
        val tally = Tally()
        val floats: List<Float> = listOf(Float.NaN, -0f, 0f, 0.3f, 1f, 1.7f, -2f, Float.POSITIVE_INFINITY)
        for (seed: Long in 1L..SEEDS) {
            runTest {
                val random = Random(seed)
                val inner = RecordingPlaybackEngine(duration = if (seed % 9 == 0L) 0L else 10_000L).apply {
                    unwindDelayMs = random.nextLong(0L, 20L)
                }
                val engine = SoundEngine(inner)
                val player: AudioPlayer = createAudioPlayer(
                    engine,
                    AudioPlayerConfig(positionUpdateIntervalMs = 100L, loadTimeout = 200.milliseconds),
                    StandardTestDispatcher(testScheduler),
                )
                val jobs: MutableList<Job> = mutableListOf()
                var budget = 0
                var counter = 0

                fun act(random: Random) {
                    tally.reactions++
                    when (random.nextInt(24)) {
                        0, 1 -> player.play()
                        2 -> player.pause()
                        3 -> player.stop()
                        4 -> player.seekTo(random.nextLong(-100L, 12_000L))
                        5 -> player.seekForward(random.nextLong(-5_000L, 20_000L))
                        6 -> player.seekBackward(random.nextLong(-5_000L, 20_000L))
                        7 -> player.replay()
                        8 -> player.setPlaybackSpeed(floats[random.nextInt(floats.size)])
                        9 -> player.setVolume(floats[random.nextInt(floats.size)])
                        10 -> player.setMuted(random.nextBoolean())
                        11 -> player.setRepeatMode(RepeatMode.entries[random.nextInt(2)])
                        12 -> { tally.nestedUnloads++; player.unload() }
                        13 -> if (random.nextInt(8) == 0) { tally.nestedReleases++; player.release() }
                        14, 15 -> {
                            tally.nestedPrepares++
                            val source: AudioSource = AudioSource.File("/m/n${counter++}.mp3")
                            jobs += backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { player.prepare(source) }
                        }
                        16 -> { tally.nestedCancels++; jobs.randomOrNull(random)?.cancel() }
                        17 -> if (!inner.appliedLooping) { tally.reports++; if (engine.reportEnd()) tally.ends++ }
                        18 -> { tally.reports++; inner.listener?.onFailed(IllegalStateException("from collector")) }
                        19, 20 -> { tally.reports++; inner.setBuffering(random.nextBoolean()) }
                        else -> Unit
                    }
                }

                fun <T> watch(name: String, flow: Flow<T>) {
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        flow.collect {
                            tally.seen[name] = (tally.seen[name] ?: 0) + 1
                            if (budget > 0 && random.nextInt(100) < 40) {
                                budget--
                                act(random)
                            }
                        }
                    }
                }
                if (engineReenters) {
                    engine.inside = { if (budget > 0 && random.nextInt(100) < 25) { budget--; act(random) } }
                }
                watch("state", player.stateFlow)
                watch("position", player.playbackPositionFlow)
                watch("buffering", player.isBufferingFlow)
                watch("speed", player.playbackSpeedFlow)
                watch("volume", player.volumeFlow)
                watch("muted", player.isMutedFlow)
                watch("repeat", player.repeatModeFlow)
                runCurrent()

                val trace: MutableList<String> = mutableListOf()
                try {
                    repeat(STEPS) { step: Int ->
                        budget = 6
                        val op: Int = random.nextInt(20)
                        val name: String = when (op) {
                            0, 1, 2 -> {
                                inner.loadDelayMs = if (random.nextBoolean()) 0L else random.nextLong(1L, 320L)
                                inner.loadFailure = if (random.nextInt(8) == 0) IllegalStateException("load $step") else null
                                val source: AudioSource = AudioSource.Remote("https://example.test/$step.mp3")
                                jobs += launch { player.prepare(source) }
                                "prepare"
                            }
                            3, 4 -> { player.play(); "play" }
                            5 -> { player.pause(); "pause" }
                            6 -> { player.stop(); "stop" }
                            7 -> { player.seekTo(random.nextLong(-100L, 12_000L)); "seek" }
                            8 -> { player.seekForward(random.nextLong(-5_000L, 20_000L)); "fwd" }
                            9 -> { player.replay(); "replay" }
                            10 -> { player.setPlaybackSpeed(floats[random.nextInt(floats.size)]); "speed" }
                            11 -> { player.setVolume(floats[random.nextInt(floats.size)]); "volume" }
                            12 -> { player.setMuted(random.nextBoolean()); "mute" }
                            13 -> { player.setRepeatMode(RepeatMode.entries[random.nextInt(2)]); "repeat" }
                            14 -> { player.unload(); "unload" }
                            15 -> { if (!inner.appliedLooping && engine.reportEnd()) tally.ends++; "reportEnd" }
                            16 -> { inner.setBuffering(random.nextBoolean()); "reportBuffering" }
                            17 -> { inner.listener?.onFailed(IllegalStateException("late")); "reportFail" }
                            else -> { advanceTimeBy(random.nextLong(1L, 400L)); "advance" }
                        }
                        trace += name
                        runCurrent()
                        val kind: String = player.stateFlow.value::class.simpleName.toString()
                        tally.seen["@$kind"] = (tally.seen["@$kind"] ?: 0) + 1
                        // Settled: nothing is mid-load, so a non-transient state is checked.
                        if (inner.activeLoads == 0 && player.stateFlow.value !is PlayerState.Preparing) {
                            check(player, engine, "seed=$seed step=$step after $name; trace=${trace.takeLast(8)}")
                        } else {
                            assertEquals(0, inner.releasesDuringLoad, "seed=$seed step=$step: engine freed under a load")
                            assertTrue(inner.maxConcurrentLoads <= 1, "seed=$seed step=$step: overlapping loads")
                        }
                    }
                    budget = 0
                    advanceTimeBy(5_000L)
                    runCurrent()
                    assertEquals(0, inner.activeLoads, "seed=$seed: a load is still running")
                    val last: PlayerState = player.stateFlow.value
                    assertTrue(last !is PlayerState.Preparing, "seed=$seed: stuck in Preparing; trace=${trace.takeLast(8)}")
                    check(player, engine, "seed=$seed final; trace=${trace.takeLast(8)}")
                    // The poll runs exactly while Playing: a moved playhead shows up, and a stopped player reads nothing.
                    val reads: Int = inner.positionReads
                    if (last is PlayerState.Playing) {
                        inner.position = (last.currentPosition + 1L).coerceAtMost(maxOf(last.duration, 1L))
                        advanceTimeBy(350L)
                        runCurrent()
                        val after: PlayerState = player.stateFlow.value
                        if (after is PlayerState.Playing) {
                            assertEquals(inner.position, after.currentPosition, "seed=$seed: Playing but the poll is not running; trace=${trace.takeLast(8)}")
                        }
                    } else {
                        advanceTimeBy(350L)
                        runCurrent()
                        assertEquals(reads, inner.positionReads, "seed=$seed: $last but the poll still reads the engine; trace=${trace.takeLast(8)}")
                    }
                } finally {
                    budget = 0
                    player.release()
                    advanceTimeBy(5_000L)
                    runCurrent()
                }
                // A prepare made after the release reports the released Error; anything else must be Idle.
                val settled: PlayerState = player.stateFlow.value
                assertTrue(
                    settled == PlayerState.Idle || (settled is PlayerState.Error && settled.cause is AudioPlayerReleasedException),
                    "seed=$seed: after release the state is $settled",
                )
                assertEquals(1, inner.disposeCount, "seed=$seed: dispose count")
            }
        }
        for (name: String in listOf("state", "position", "buffering", "speed", "volume", "muted", "repeat")) {
            assertTrue((tally.seen[name] ?: 0) > 100, "control: the $name flow must change often, saw ${tally.seen}")
        }
        assertTrue(tally.reactions > 1_000, "control: collectors must re-enter, saw ${tally.reactions}")
        assertTrue(tally.nestedPrepares > 50 && tally.nestedUnloads > 30 && tally.nestedReleases > 3 && tally.reports > 100, "control: ${tally.nestedPrepares} ${tally.nestedUnloads} ${tally.nestedReleases} ${tally.reports}")
        assertTrue(tally.ends > MIN_ENDS, "control: ends must be delivered, saw ${tally.ends}")
        for (name: String in listOf("Idle", "Ready", "Playing", "Paused", "Completed", "Error")) {
            assertTrue((tally.seen["@$name"] ?: 0) > 20, "control: the walk must visit $name, saw ${tally.seen}")
        }
    }

    private companion object {
        const val SEEDS: Long = 1500L
        const val STEPS: Int = 50

        /** About half of the ends the smaller of the two walks delivers. */
        const val MIN_ENDS: Int = 60
    }
}
