package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 7 (storm and lifecycle chaos): an engine that calls the player from inside random engine calls, callers
 * cancelled before their prepare begins, random lengths including unknown. After every settled step: the engine is never
 * called after `dispose`, `dispose` runs at most once, loads never overlap, a player that is not `Playing` keeps no poll,
 * a `Playing` one runs over a started engine and `Idle` is at position `0`. Seed in every message.
 * Exclusions (separate findings): re-entry from inside the release of a cancelled prepare, from the rewind seek of a
 * repeat-One restart, from `pause()`, and from the position read of a poll tick.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerReentryWalkAdvP7Test {

    private class Engine(val random: Random) : PlaybackEngine {
        var sink: PlaybackEngineListener? = null
        var running: Boolean = false
        var loaded: Boolean = false
        var position: Long = 0L
        var length: Long = 10_000L
        var loadDelay: Long = 0L
        var active: Int = 0
        var disposes: Int = 0
        val problems: MutableList<String> = mutableListOf()
        var react: (String) -> Unit = {}

        private fun enter(name: String) {
            if (disposes > 0) problems += "$name after dispose"
        }

        override fun setListener(listener: PlaybackEngineListener?) {
            enter("setListener")
            sink = listener
        }

        override suspend fun load(source: AudioSource) {
            enter("load")
            if (active > 0) problems += "overlapping loads"
            active++
            try {
                if (loadDelay > 0L) delay(loadDelay)
                react("load")
                loaded = true
                running = false
                position = 0L
            } finally {
                active--
            }
        }

        override fun start() {
            enter("start"); running = true; react("start")
        }

        override fun pause() {
            enter("pause"); running = false; react("pause")
        }

        override fun seekTo(positionMs: Long) {
            enter("seekTo"); position = if (length > 0) minOf(positionMs, length) else positionMs; react("seekTo")
        }

        override fun setSpeed(speed: Float) {
            enter("setSpeed"); react("setSpeed")
        }

        override fun setVolume(volume: Float) {
            enter("setVolume"); react("setVolume")
        }

        override fun setLooping(looping: Boolean) {
            enter("setLooping"); react("setLooping")
        }

        override fun durationMs(): Long {
            enter("durationMs"); react("durationMs"); return length
        }

        override fun positionMs(): Long {
            enter("positionMs"); react("positionMs"); return position
        }

        override fun release() {
            enter("release"); running = false; loaded = false; react("release")
        }

        override fun dispose() {
            enter("dispose"); disposes++
        }
    }

    @Test
    fun `an engine calling back from any call never leaves a poll or a stopped engine behind`() {
        val found: MutableList<String> = mutableListOf()
        var reactions = 0
        var cancelledEntries = 0
        var playingChecks = 0
        var restingChecks = 0
        for (seed: Long in 1L..400L) {
            runTest(timeout = 60.seconds) {
                val random = Random(seed)
                val engine = Engine(random)
                val timers = CountingDispatcherAdvP4(StandardTestDispatcher(testScheduler))
                val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(positionUpdateIntervalMs = 100L, loadTimeout = 200.milliseconds), timers)
                val jobs: MutableList<Job> = mutableListOf()
                var budget = 0
                var depth = 0
                var cancelling = false
                var restarting = false
                var ticking = false
                val trace: MutableList<String> = mutableListOf()

                fun prepare(label: String, cancelAtEntry: Boolean) {
                    val source: AudioSource = AudioSource.Remote("https://example.test/$label.mp3")
                    jobs += if (cancelAtEntry) {
                        cancelledEntries++
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            coroutineContext.cancel()
                            cancelling = true
                            try {
                                player.prepare(source)
                            } finally {
                                cancelling = false
                            }
                        }
                    } else {
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { player.prepare(source) }
                    }
                }

                engine.react = react@{ name: String ->
                    if (budget <= 0 || depth > 2 || random.nextInt(100) >= 8) return@react
                    if (cancelling && name == "release") return@react
                    if (restarting && name == "seekTo") return@react
                    if (name == "pause" || (name == "positionMs" && ticking)) return@react
                    budget--
                    depth++
                    reactions++
                    val op: Int = random.nextInt(16)
                    trace += "<$name:$op>"
                    try {
                        when (op) {
                            0 -> player.play()
                            1 -> player.pause()
                            2 -> player.stop()
                            3 -> player.seekTo(random.nextLong(0L, 12_000L))
                            4 -> player.seekForward(3_000L)
                            5 -> player.replay()
                            6 -> player.setPlaybackSpeed(1.5f)
                            7 -> player.setMuted(random.nextBoolean())
                            8 -> player.setRepeatMode(RepeatMode.entries[random.nextInt(2)])
                            9 -> player.unload()
                            10 -> if (random.nextInt(6) == 0) player.release()
                            11 -> prepare("n$reactions", false)
                            12 -> if (name != "load") {
                                engine.running = false
                                engine.position = if (engine.length > 0L) engine.length else 9_000L
                                engine.sink?.onCompleted()
                            }
                            13 -> if (name != "load") engine.sink?.onFailed(IllegalStateException("re"))
                            14 -> engine.sink?.onBufferingChanged(random.nextBoolean())
                            else -> player.seekBackward(1_000L)
                        }
                    } finally {
                        depth--
                    }
                }
                try {
                    repeat(40) { step: Int ->
                        budget = 3
                        val op: Int = random.nextInt(18)
                        trace += "$op"
                        when (op) {
                            0, 1, 2 -> {
                                engine.loadDelay = if (random.nextBoolean()) 0L else random.nextLong(1L, 300L)
                                engine.length = if (random.nextInt(4) == 0) 0L else 10_000L
                                prepare("s$step", false)
                            }
                            3 -> prepare("c$step", true)
                            4, 5, 15, 16 -> player.play()
                            6 -> player.pause()
                            7 -> player.stop()
                            8 -> player.seekTo(random.nextLong(0L, 12_000L))
                            9 -> player.replay()
                            10 -> player.setRepeatMode(RepeatMode.entries[random.nextInt(2)])
                            11 -> player.unload()
                            12 -> if (engine.running) {
                                restarting = player.repeatModeFlow.value == RepeatMode.One
                                engine.running = false
                                engine.position = if (engine.length > 0L) engine.length else 9_000L
                                engine.sink?.onCompleted()
                                restarting = false
                            }
                            13 -> jobs.randomOrNull(random)?.cancel()
                            14 -> if (random.nextInt(4) == 0) player.release()
                            else -> {
                                ticking = true
                                advanceTimeBy(random.nextLong(1L, 350L))
                                runCurrent()
                                ticking = false
                            }
                        }
                        runCurrent()
                        ticking = true
                        advanceTimeBy(350L)
                        runCurrent()
                        val state: PlayerState = player.stateFlow.value
                        val before: Int = timers.armed.value
                        advanceTimeBy(250L)
                        runCurrent()
                        ticking = false
                        val settledState: PlayerState = player.stateFlow.value
                        val label = "seed $seed step $step state $settledState trace ${trace.takeLast(8)}"
                        if (engine.problems.isNotEmpty()) found += "$label: ${engine.problems}"
                        if (engine.disposes > 1) found += "$label: disposed ${engine.disposes} times"
                        if (settledState !is PlayerState.Playing && settledState == state && timers.armed.value != before &&
                            engine.active == 0 && settledState != PlayerState.Preparing
                        ) {
                            found += "$label: poll armed while not playing"
                        }
                        if (settledState is PlayerState.Playing) {
                            playingChecks++
                            if (!engine.running) found += "$label: Playing over a stopped engine"
                            if (timers.armed.value == before) found += "$label: Playing without a poll"
                        } else {
                            restingChecks++
                        }
                        if (settledState == PlayerState.Idle && player.playbackPositionFlow.value != 0L) found += "$label: Idle at ${player.playbackPositionFlow.value}"
                        if ((settledState is PlayerState.Ready || settledState is PlayerState.Paused) && engine.running) {
                            found += "$label: resting state over a running engine"
                        }
                        if (found.isNotEmpty()) return@repeat
                    }
                } finally {
                    engine.react = {}
                    player.release()
                    runCurrent()
                }
            }
            if (found.size > 12) break
        }
        assertTrue(found.isEmpty(), found.take(12).joinToString("\n"))
        assertTrue(reactions > 500 && cancelledEntries > 200 && playingChecks > 100 && restingChecks > 200, "control: $reactions $cancelledEntries $playingChecks $restingChecks")
    }
}
