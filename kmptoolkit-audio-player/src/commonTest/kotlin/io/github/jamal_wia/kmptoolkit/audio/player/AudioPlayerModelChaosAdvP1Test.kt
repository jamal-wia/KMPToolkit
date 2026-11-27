package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 1, own attack: a seeded random walk over every player operation and every engine report, checking after each
 * step the invariants the KDoc states for the state, the position flow, the stall flag and what the engine was told:
 * `Playing` only while the engine was last started, `Ready`/`Paused` never over a running engine, `Idle` means position `0`
 * and no stall, the effective volume, the looping flag and (while playing) the speed reach the engine, `Paused` and `Completed`
 * carry the playhead the position flow reports. Single-threaded, virtual time, the seed is in every failure message.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerModelChaosAdvP1Test {

    /** Remembers whether the engine is producing sound: start sets it, pause, release and a reported end clear it. */
    private class SoundEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var running: Boolean = false

        /** Runs after every transport and settings call and inside release: a platform reporting from within its own calls. */
        var inside: (() -> Unit)? = null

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

        override fun seekTo(positionMs: Long) {
            inner.seekTo(positionMs)
            inside?.invoke()
        }

        override fun setSpeed(speed: Float) {
            inner.setSpeed(speed)
            inside?.invoke()
        }

        override fun setVolume(volume: Float) {
            inner.setVolume(volume)
            inside?.invoke()
        }

        override fun release() {
            running = false
            inner.release()
            inside?.invoke()
        }

        fun reportEnd() {
            inner.position = inner.duration
            running = false
            inner.listener?.onCompleted()
        }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(positionUpdateIntervalMs = 100L, loadTimeout = Duration.INFINITE), StandardTestDispatcher(testScheduler))

    private fun check(player: AudioPlayer, engine: SoundEngine, label: String) {
        val state: PlayerState = player.stateFlow.value
        val position: Long = player.playbackPositionFlow.value
        val inner: RecordingPlaybackEngine = engine.inner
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
        if (state is PlayerState.Paused) assertEquals(state.currentPosition, position, "$label: Paused position")
        if (state.isPlayable) {
            val effective: Float = if (player.isMutedFlow.value) 0f else player.volumeFlow.value
            assertEquals(effective, inner.appliedVolume, "$label: engine volume")
            assertEquals(player.repeatModeFlow.value == RepeatMode.One, inner.appliedLooping, "$label: engine looping")
        }
        if (state is PlayerState.Playing) assertEquals(player.playbackSpeedFlow.value, inner.appliedSpeed, "$label: engine speed while playing")
        assertEquals(0, inner.releasesDuringLoad, "$label: engine freed under a load")
        assertEquals(true, inner.maxConcurrentLoads <= 1, "$label: overlapping loads")
        assertEquals(true, player.playbackSpeedFlow.value in player.playbackSpeedRange, "$label: speed outside its range")
    }

    @Test
    fun `random walks over every operation keep the documented invariants`() = walk(reportsFromInside = false)

    /**
     * The same walk with the platform also reporting from inside its own calls (`PlaybackEngine`: "The listener may be called
     * ... from inside one of these calls"): a completion, a failure or a stall at the end of `start`, `pause`, `seekTo`,
     * `setSpeed`, `setVolume` and `release`. Only the invariants an Error state does not excuse are checked.
     */
    @Test
    fun `random walks with reports from inside engine calls keep the documented invariants`() = walk(reportsFromInside = true)

    private fun walk(reportsFromInside: Boolean) {
        val visited: MutableMap<String, Int> = mutableMapOf()
        var injected = 0
        val floats: List<Float> = listOf(Float.NaN, -0f, 0f, 0.3f, 1f, 1.7f, -2f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)
        for (seed: Long in 1L..150L) {
            runTest {
                val random = Random(seed)
                val inner = RecordingPlaybackEngine(duration = if (seed % 7 == 0L) 0L else 10_000L)
                val engine = SoundEngine(inner)
                val player: AudioPlayer = newPlayer(engine)
                if (reportsFromInside) {
                    engine.inside = {
                        when (random.nextInt(14)) {
                            0 -> if (!inner.appliedLooping) { injected++; engine.reportEnd() }
                            1 -> { injected++; inner.listener?.onFailed(IllegalStateException("from inside")) }
                            2 -> { injected++; inner.setBuffering(random.nextBoolean()) }
                            else -> Unit
                        }
                    }
                }
                val trace: MutableList<String> = mutableListOf()
                try {
                    repeat(60) { step: Int ->
                        val op: Int = random.nextInt(22)
                        val name: String = when (op) {
                            0 -> { player.prepare(AudioSource.Remote("https://example.test/$step.mp3")); "prepare" }
                            1 -> { inner.loadFailure = IllegalStateException("load $step"); player.prepare(AudioSource.File("/m/$step.mp3")); inner.loadFailure = null; "prepareFail" }
                            2, 3 -> { player.play(); "play" }
                            4 -> { player.pause(); "pause" }
                            5 -> { player.stop(); "stop" }
                            6 -> { player.seekTo(random.nextLong(-100L, 12_000L)); "seek" }
                            7 -> { player.seekForward(random.nextLong(-5_000L, 20_000L)); "fwd" }
                            8 -> { player.seekBackward(random.nextLong(-5_000L, 20_000L)); "back" }
                            9 -> { player.replay(); "replay" }
                            10 -> { player.setPlaybackSpeed(floats[random.nextInt(floats.size)]); "speed" }
                            11 -> { player.setVolume(floats[random.nextInt(floats.size)]); "volume" }
                            12 -> { player.setMuted(random.nextBoolean()); "mute" }
                            13 -> { player.setRepeatMode(RepeatMode.entries[random.nextInt(2)]); "repeat" }
                            14 -> { player.unload(); "unload" }
                            15 -> { if (!inner.appliedLooping) engine.reportEnd(); "reportEnd" }
                            16 -> { inner.listener?.onFailed(IllegalStateException("late failure")); "reportFail" }
                            17, 18 -> { inner.setBuffering(random.nextBoolean()); "reportBuffering" }
                            19 -> { inner.position = random.nextLong(0L, 11_000L); "movePlayhead" }
                            else -> { advanceTimeBy(random.nextLong(1L, 400L)); runCurrent(); "advance" }
                        }
                        trace += name
                        val visitedName: String = player.stateFlow.value::class.simpleName.toString()
                        visited[visitedName] = (visited[visitedName] ?: 0) + 1
                        check(player, engine, "seed=$seed step=$step after $name; trace=${trace.takeLast(8)}")
                    }
                } finally {
                    player.release()
                }
                assertEquals(PlayerState.Idle, player.stateFlow.value, "seed=$seed: after release")
            }
        }
        if (reportsFromInside) assertEquals(true, injected > 100, "control: reports from inside engine calls must actually happen, saw $injected")
        for (name: String in listOf("Idle", "Preparing", "Ready", "Playing", "Paused", "Completed", "Error")) {
            if (name != "Preparing") assertEquals(true, (visited[name] ?: 0) > 50, "control: the walk must visit $name often, saw $visited")
        }
    }

    /**
     * Loads in flight: a seeded walk of overlapping prepares (random load times against a 200 ms deadline, some failing), caller
     * cancellations, unloads, plays and a final release. `AudioPlayer.prepare` / "One load at a time": the engine never runs two
     * loads or is freed under one; once everything has unwound the player is not `Preparing`, no load is active, a released
     * player is `Idle` and was disposed exactly once.
     */
    @Test
    fun `random walks over overlapping loads settle with one load at a time`() {
        var timeouts = 0
        var readies = 0
        for (seed: Long in 1L..120L) {
            runTest {
                val random = Random(seed)
                val inner = RecordingPlaybackEngine(duration = 10_000L).apply { unwindDelayMs = random.nextLong(0L, 30L) }
                val engine = SoundEngine(inner)
                val player: AudioPlayer = createAudioPlayer(
                    engine,
                    AudioPlayerConfig(loadTimeout = 200.milliseconds),
                    StandardTestDispatcher(testScheduler),
                )
                val calls: MutableList<Job> = mutableListOf()
                var released = false
                try {
                    repeat(40) { step: Int ->
                        when (random.nextInt(9)) {
                            0, 1, 2 -> {
                                inner.loadDelayMs = random.nextLong(0L, 320L)
                                inner.loadFailure = if (random.nextInt(6) == 0) IllegalStateException("load $step") else null
                                val source: AudioSource = AudioSource.File("/m/$step.mp3")
                                calls += launch { player.prepare(source) }
                            }
                            3 -> calls.randomOrNull(random)?.cancel()
                            4 -> player.unload()
                            5 -> player.play()
                            6 -> player.pause()
                            7 -> if (step > 30 && random.nextInt(3) == 0) { player.release(); released = true }
                            else -> Unit
                        }
                        advanceTimeBy(random.nextLong(0L, 150L))
                        runCurrent()
                        assertEquals(true, inner.maxConcurrentLoads <= 1, "seed=$seed step=$step: overlapping loads")
                        assertEquals(0, inner.releasesDuringLoad, "seed=$seed step=$step: engine freed under a load")
                        val now: PlayerState = player.stateFlow.value
                        if (now is PlayerState.Error && now.cause is AudioPlayerLoadTimeoutException) timeouts++
                        if (now is PlayerState.Ready) readies++
                    }
                    advanceTimeBy(5_000L)
                    runCurrent()
                    calls.forEach { it.join() }
                    assertEquals(0, inner.activeLoads, "seed=$seed: a load is still running")
                    assertEquals(false, player.stateFlow.value is PlayerState.Preparing, "seed=$seed: stuck in Preparing")
                    if (released) {
                        val last: PlayerState = player.stateFlow.value
                        val ok: Boolean = last == PlayerState.Idle || (last is PlayerState.Error && last.cause is AudioPlayerReleasedException)
                        assertEquals(true, ok, "seed=$seed: a released player settled on $last")
                        assertEquals(1, inner.disposeCount, "seed=$seed: dispose count after release")
                    }
                    if (player.stateFlow.value is PlayerState.Playing) assertEquals(true, engine.running, "seed=$seed: Playing over a stopped engine")
                } finally {
                    player.release()
                    advanceTimeBy(5_000L)
                    runCurrent()
                }
                assertEquals(1, inner.disposeCount, "seed=$seed: disposed exactly once overall")
                assertEquals(0, inner.releasesDuringLoad, "seed=$seed: engine freed under a load")
            }
        }
        assertEquals(true, timeouts > 20 && readies > 20, "control: the walk must time loads out and finish them, saw timeouts=$timeouts readies=$readies")
    }
}
