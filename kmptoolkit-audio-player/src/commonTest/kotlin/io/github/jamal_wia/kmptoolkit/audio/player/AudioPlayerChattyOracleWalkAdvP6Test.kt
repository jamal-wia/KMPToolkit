package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 6 (hostile engine, oracle walk): the walk of `AudioPlayerOracleWalkAdvP6Test` against an engine that is also
 * chatty inside its own calls, as the contract allows: `start()` can find the playhead already at its end and report the stall
 * and the end from inside, `pause()` can report a stall, and `release()` reports a late stall, failure and end of the source it is
 * dropping. Extra sentences: `PlaybackEngine` "The listener may be called from any thread, including from inside one of these
 * calls"; "Never call the listener after release returns" (a report made inside it is still the dropped source's, stale);
 * `AudioPlayer` lifecycle rule 6 and `isBufferingFlow` "false whenever no source is loaded, reset on every new prepare".
 *
 * An end that arrives although the engine was told to loop is the "mode changed just as the platform posted the end" race:
 * under `RepeatMode.One` the player starts the source over at the chosen speed.
 *
 * Original text of the base walk: a seeded walk over every transport, settings and engine event against an
 * independent, contract-derived model of the next state CLASS, with an engine that obeys the contract and forgets what
 * it may forget (a load forgets every setting, `start()` puts the rate back to normal).
 *
 * Sentences: `AudioPlayer` KDoc of `play` ("Ignored unless isPlayable ... ignored while already Playing"; "In Completed starts
 * over"), `pause` ("Ignored unless currently Playing"), `stop` ("Ends in Ready"), `seekTo` ("Playing stays playing and paused
 * stays paused; seeking out of Completed moves to Paused"), `replay`, `setRepeatMode` ("Under One the state never becomes
 * Completed"), `playbackPositionFlow`, `setPlaybackSpeed` ("Takes effect immediately while playing"), `setVolume`,
 * `setMuted`, and `PlaybackEngine` ("settings pushed ... the player also pushes them again before it publishes Ready").
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerChattyOracleWalkAdvP6Test {

    private enum class Cls { Idle, Ready, Playing, Paused, Completed, Error }

    private class ModelEngine(val length: Long, val chatter: Random) : PlaybackEngine {
        var captured: PlaybackEngineListener? = null
        var endedOnStart: Boolean = false
        var loopEnds: Int = 0
        var sink: PlaybackEngineListener? = null
        var loaded: Boolean = false
        var running: Boolean = false
        var pos: Long = 0L
        var rate: Float = 1f
        var vol: Float = 1f
        var loop: Boolean = false
        var loadFails: Boolean = false

        override fun setListener(listener: PlaybackEngineListener?) {
            this.sink = listener
            if (listener != null) captured = listener
        }

        override suspend fun load(source: AudioSource) {
            loaded = false
            running = false
            pos = 0L
            // A load forgets every setting (the player pushes them again before Ready).
            rate = 1f
            vol = 1f
            loop = false
            if (loadFails) throw IllegalStateException("load refused")
            loaded = true
        }

        override fun start() {
            if (!loaded) return
            if (!loop && pos < length && chatter.nextInt(5) == 0) {
                // The playhead was at its end the moment output began: the stall and the end are reported from inside start.
                pos = length
                running = false
                endedOnStart = true
                sink?.onBufferingChanged(true)
                sink?.onCompleted()
                return
            }
            running = true
            // A platform may put the rate back on start (AVPlayer.play()).
            rate = 1f
        }

        override fun pause() {
            running = false
            if (loaded && chatter.nextInt(4) == 0) sink?.onBufferingChanged(true)
        }

        override fun seekTo(positionMs: Long) {
            if (!loaded) return
            pos = positionMs.coerceIn(0L, length)
            if (pos >= length) {
                if (running) {
                    if (loop) {
                        pos = 0L
                    } else {
                        running = false
                        sink?.onCompleted()
                    }
                }
            }
        }

        override fun setSpeed(speed: Float) {
            rate = speed
        }

        override fun setVolume(volume: Float) {
            this.vol = volume
        }

        override fun setLooping(looping: Boolean) {
            this.loop = looping
        }

        override fun durationMs(): Long = if (loaded) length else 0L

        override fun positionMs(): Long = pos

        override fun release() {
            val late: PlaybackEngineListener? = captured
            if (loaded && late != null && chatter.nextInt(2) == 0) {
                // Reports of the source being dropped, made from inside the call that drops it.
                late.onBufferingChanged(true)
                late.onFailed(IllegalStateException("late failure of the dropped source"))
                late.onCompleted()
            }
            loaded = false
            running = false
            pos = 0L
        }

        /** Real playback between two polls. */
        fun advance(ms: Long) {
            if (!running) return
            pos += ms
            if (pos >= length) {
                // Most loops wrap by themselves; now and then the platform had already posted the end when the mode changed to
                // One, and the completion arrives although the engine was told to loop (the player starts over).
                if (loop && chatter.nextInt(2) != 0) {
                    pos %= length
                } else {
                    if (loop) loopEnds++
                    pos = length
                    running = false
                    sink?.onCompleted()
                }
            }
        }
    }

    private suspend fun TestScope.settle() {
        runCurrent()
        advanceTimeBy(POLL_MS)
        runCurrent()
    }

    @Test
    fun `150 seeded walks with a chatty engine agree with an independent model of the next state`() = runTest(timeout = 120.seconds) {
        val failures: MutableList<String> = mutableListOf()
        val visits: MutableMap<String, Int> = mutableMapOf()
        var loopEndsReported: Int = 0
        for (seed in 0 until SEEDS) {
            if (failures.isNotEmpty()) break
            val random = Random(seed)
            val engine = ModelEngine(length = LENGTH, chatter = Random(seed * 31 + 7))
            val player: AudioPlayer = createAudioPlayer(
                engine,
                AudioPlayerConfig(positionUpdateIntervalMs = POLL_MS, loadTimeout = Duration.INFINITE),
                StandardTestDispatcher(testScheduler),
            )
            val log: MutableList<String> = mutableListOf()
            var cls: Cls = Cls.Idle
            var repeat: RepeatMode = RepeatMode.Off
            var speed: Float = 1f
            var volume: Float = 1f
            var muted: Boolean = false
            try {
                for (step in 0 until STEPS) {
                    // Failures, unloads and broken playback are rare, so the walk spends its steps in the playable states.
                    val roll: Int = random.nextInt(60)
                    val op: Int = when {
                        (cls == Cls.Idle || cls == Cls.Error) && random.nextInt(4) != 0 -> 0
                        roll == 0 -> 1
                        roll == 1 -> 16
                        roll == 2 -> 17
                        else -> WEIGHTED[random.nextInt(WEIGHTED.size)]
                    }
                    val wasPlayable: Boolean = cls == Cls.Ready || cls == Cls.Playing || cls == Cls.Paused || cls == Cls.Completed
                    val label: String
                    when (op) {
                        0 -> {
                            label = "prepare"
                            engine.loadFails = false
                            player.prepare(AudioSource.Remote("https://example.test/$seed-$step.mp3"))
                            cls = Cls.Ready
                        }
                        1 -> {
                            label = "prepareFails"
                            engine.loadFails = true
                            player.prepare(AudioSource.Remote("https://example.test/$seed-$step.mp3"))
                            engine.loadFails = false
                            cls = Cls.Error
                        }
                        2, 3, 4 -> {
                            label = "play"
                            engine.endedOnStart = false
                            player.play()
                            if (cls == Cls.Ready || cls == Cls.Paused || cls == Cls.Completed) {
                                cls = if (engine.endedOnStart) Cls.Completed else Cls.Playing
                            }
                        }
                        5 -> {
                            label = "pause"
                            player.pause()
                            if (cls == Cls.Playing) cls = Cls.Paused
                        }
                        6 -> {
                            label = "stop"
                            player.stop()
                            if (wasPlayable) cls = Cls.Ready
                        }
                        7 -> {
                            val x: Long = random.nextLong(0L, LENGTH + 2_000L)
                            label = "seekTo($x)"
                            if (cls == Cls.Completed && x >= LENGTH) continue
                            player.seekTo(x)
                            cls = afterSeek(cls, x >= LENGTH, repeat)
                        }
                        8 -> {
                            val a: Long = random.nextLong(1L, 6_000L)
                            label = "seekForward($a)"
                            if (cls == Cls.Completed) continue
                            val target: Long = (engine.pos + a).coerceAtMost(LENGTH)
                            player.seekForward(a)
                            cls = afterSeek(cls, target >= LENGTH, repeat)
                        }
                        9 -> {
                            val a: Long = random.nextLong(1L, 6_000L)
                            label = "seekBackward($a)"
                            player.seekBackward(a)
                            cls = afterSeek(cls, false, repeat)
                        }
                        10 -> {
                            label = "replay"
                            engine.endedOnStart = false
                            player.replay()
                            if (wasPlayable) cls = if (engine.endedOnStart) Cls.Completed else Cls.Playing
                        }
                        11 -> {
                            val m: RepeatMode = RepeatMode.entries[random.nextInt(2)]
                            label = "repeat($m)"
                            player.setRepeatMode(m)
                            repeat = m
                        }
                        12 -> {
                            val s: Float = 0.25f + random.nextInt(12) * 0.25f
                            label = "speed($s)"
                            player.setPlaybackSpeed(s)
                            speed = s
                        }
                        13 -> {
                            val v: Float = random.nextInt(5) / 4f
                            label = "volume($v)"
                            player.setVolume(v)
                            volume = v
                        }
                        14 -> {
                            muted = !muted
                            label = "muted($muted)"
                            player.setMuted(muted)
                        }
                        15 -> {
                            val ms: Long = if (random.nextBoolean()) random.nextLong(100L, 4_000L) else random.nextLong(4_000L, 9_000L)
                            label = "advance($ms)"
                            val wasRunning: Boolean = engine.running
                            val atEndBefore: Boolean = engine.pos + ms >= LENGTH
                            engine.advance(ms)
                            if (cls == Cls.Playing && wasRunning && atEndBefore && repeat == RepeatMode.Off) cls = Cls.Completed
                        }
                        16 -> {
                            label = "unload"
                            player.unload()
                            cls = Cls.Idle
                        }
                        else -> {
                            label = "failPlayback"
                            if (wasPlayable) {
                                engine.running = false
                                engine.sink?.onFailed(IllegalStateException("playback broke"))
                                cls = Cls.Error
                            }
                        }
                    }
                    log += label
                    settle()
                    val state: PlayerState = player.stateFlow.value
                    val actual: Cls = when (state) {
                        PlayerState.Idle -> Cls.Idle
                        PlayerState.Preparing -> Cls.Idle
                        is PlayerState.Ready -> Cls.Ready
                        is PlayerState.Playing -> Cls.Playing
                        is PlayerState.Paused -> Cls.Paused
                        is PlayerState.Completed -> Cls.Completed
                        is PlayerState.Error -> Cls.Error
                    }
                    val why = "seed=$seed step=$step ops=${log.takeLast(8)} model=$cls state=$state enginePos=${engine.pos} running=${engine.running}"
                    if (actual != cls) {
                        failures += "class: $why"
                        break
                    }
                    if ((state is PlayerState.Playing) != engine.running) {
                        failures += "engine running disagrees: $why"
                        break
                    }
                    if ((label == "unload" || label == "prepare") && player.isBufferingFlow.value) {
                        failures += "a stall of a dropped source was published after $label: $why"
                        break
                    }
                    if (actual == Cls.Completed && player.isBufferingFlow.value) {
                        failures += "Completed is buffering: $why"
                        break
                    }
                    if (engine.endedOnStart && (label == "play" || label == "replay")) visits["EndOnStart"] = (visits["EndOnStart"] ?: 0) + 1
                    visits[actual.name] = (visits[actual.name] ?: 0) + 1
                    if (actual == Cls.Playing && engine.rate == speed && speed != 1f) visits["PlayingAtChosenRate"] = (visits["PlayingAtChosenRate"] ?: 0) + 1
                    if (actual == Cls.Completed && label.startsWith("seek")) visits["CompletedBySeek"] = (visits["CompletedBySeek"] ?: 0) + 1
                    val playable: Boolean = actual == Cls.Ready || actual == Cls.Playing || actual == Cls.Paused || actual == Cls.Completed
                    if (playable) {
                        val effective: Float = if (muted) 0f else volume
                        if (engine.vol != effective) {
                            failures += "engine volume ${engine.vol} expected $effective: $why"
                            break
                        }
                        if (engine.loop != (repeat == RepeatMode.One)) {
                            failures += "engine looping ${engine.loop} under $repeat: $why"
                            break
                        }
                        if (player.playbackPositionFlow.value != engine.pos) {
                            failures += "position flow ${player.playbackPositionFlow.value} != engine ${engine.pos}: $why"
                            break
                        }
                    }
                    if (actual == Cls.Playing && engine.rate != speed) {
                        failures += "engine rate ${engine.rate} expected $speed while Playing: $why"
                        break
                    }
                    if (actual == Cls.Completed && repeat == RepeatMode.One && false) Unit
                    if (player.playbackSpeedFlow.value != speed || player.volumeFlow.value != volume || player.isMutedFlow.value != muted || player.repeatModeFlow.value != repeat) {
                        failures += "settings flows disagree: $why"
                        break
                    }
                }
            } finally {
                loopEndsReported += engine.loopEnds
                player.release()
                runCurrent()
            }
        }
        assertEquals(emptyList(), failures, "first disagreement")
        assertTrue(loopEndsReported >= 20, "control: only $loopEndsReported ends arrived at an engine told to loop")
        // Controls: the walk really reached the interesting corners (a walk that never leaves Idle proves nothing).
        for (name in listOf("Ready", "Playing", "Paused", "Completed", "Error", "Idle", "PlayingAtChosenRate", "CompletedBySeek", "EndOnStart")) {
            assertTrue((visits[name] ?: 0) >= 50, "control: $name was visited only ${visits[name]} times, $visits")
        }
    }

    private fun afterSeek(cls: Cls, landsOnEnd: Boolean, repeat: RepeatMode): Cls = when (cls) {
        Cls.Playing -> if (landsOnEnd && repeat == RepeatMode.Off) Cls.Completed else Cls.Playing
        Cls.Paused -> Cls.Paused
        Cls.Ready -> Cls.Ready
        Cls.Completed -> Cls.Paused
        else -> cls
    }

    private companion object {
        val WEIGHTED: IntArray = intArrayOf(0, 2, 2, 2, 3, 4, 5, 5, 6, 7, 7, 8, 9, 10, 11, 12, 13, 14, 15, 15, 15)
        const val SEEDS: Int = 150
        const val STEPS: Int = 80
        const val LENGTH: Long = 10_000L
        const val POLL_MS: Long = 100L
    }
}
