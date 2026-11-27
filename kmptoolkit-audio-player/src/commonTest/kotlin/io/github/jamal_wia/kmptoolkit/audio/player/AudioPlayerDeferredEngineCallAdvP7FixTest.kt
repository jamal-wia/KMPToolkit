package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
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
 * The rule of [PlaybackEngine]: a call to the [AudioPlayer] made from inside an engine method runs after the player's
 * current transition, the way a listener report made from there does, and returns before it has taken effect.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerDeferredEngineCallAdvP7FixTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    /** An engine whose every method except `load` runs [hook] with its own name. */
    private class HookEngine : PlaybackEngine {
        var sink: PlaybackEngineListener? = null
        var running: Boolean = false
        var position: Long = 0L
        var length: Long = 10_000L
        var loadDelay: Long = 0L
        var loads: Int = 0
        var disposes: Int = 0
        var endDuringSeek: Boolean = false
        var releaseFailure: Throwable? = null
        val problems: MutableList<String> = mutableListOf()
        var hook: (String) -> Unit = {}

        var inSeek: Boolean = false
        /** An end only where the contract allows one (played to it while started, a late one at the end, a seek onto it). */
        fun endInContract() {
            val atEnd: Boolean = length > 0L && position >= length
            if (if (inSeek) !atEnd else !(running || atEnd)) return
            end()
        }

        fun end() {
            running = false
            position = if (length > 0L) length else 9_000L
            sink?.onCompleted()
        }

        private fun enter(name: String) {
            if (disposes > 0) problems += "$name after dispose"
        }

        override fun setListener(listener: PlaybackEngineListener?) {
            enter("setListener")
            if (listener != null) sink = listener
            hook("setListener")
        }

        override suspend fun load(source: AudioSource) {
            enter("load")
            if (loads > 0) problems += "overlapping loads"
            loads++
            try {
                if (loadDelay > 0L) delay(loadDelay)
                running = false
                position = 0L
            } finally {
                loads--
            }
        }

        override fun start() {
            enter("start"); running = true; hook("start")
        }

        override fun pause() {
            enter("pause"); running = false; hook("pause")
        }

        override fun seekTo(positionMs: Long) {
            enter("seekTo")
            position = if (length > 0L) minOf(positionMs, length) else positionMs
            if (endDuringSeek) {
                endDuringSeek = false
                running = false
                sink?.onCompleted()
            }
            inSeek = true
            try { hook("seekTo") } finally { inSeek = false }
        }

        override fun setSpeed(speed: Float) {
            enter("setSpeed"); hook("setSpeed")
        }

        override fun setVolume(volume: Float) {
            enter("setVolume"); hook("setVolume")
        }

        override fun setLooping(looping: Boolean) {
            enter("setLooping"); hook("setLooping")
        }

        override fun durationMs(): Long {
            enter("durationMs"); hook("durationMs"); return length
        }

        override fun positionMs(): Long {
            enter("positionMs"); hook("positionMs"); return position
        }

        override fun release() {
            enter("release"); running = false; hook("release")
            releaseFailure?.let { throw it }
        }

        override fun dispose() {
            enter("dispose"); disposes++; hook("dispose")
        }
    }

    private class Transition(
        val name: String,
        val setUp: suspend TestScope.(AudioPlayer, HookEngine) -> Unit,
        val run: suspend TestScope.(AudioPlayer, HookEngine) -> Unit,
        /** The engine methods hooked, `null` for every one the transition calls. */
        val only: Set<String>? = null,
    )

    private val playing: suspend TestScope.(AudioPlayer, HookEngine) -> Unit = { player, engine ->
        player.prepare(source)
        player.play()
        engine.position = 4_000L
    }

    private fun transport(name: String, action: (AudioPlayer) -> Unit): Transition =
        Transition(name, playing, { player, _ -> action(player) })

    private val transitions: List<Transition> = listOf(
        Transition("play", { player, _ -> player.prepare(source) }, { player, _ -> player.play() }),
        Transition(
            "play from the end",
            { player, engine -> playing(player, engine); engine.end(); runCurrent() },
            { player, _ -> player.play() },
        ),
        transport("pause") { it.pause() },
        transport("stop") { it.stop() },
        transport("seekTo") { it.seekTo(3_000L) },
        transport("seekForward") { it.seekForward(1_000L) },
        transport("seekBackward") { it.seekBackward(1_000L) },
        transport("replay") { it.replay() },
        transport("setPlaybackSpeed") { it.setPlaybackSpeed(1.25f) },
        transport("setVolume") { it.setVolume(0.5f) },
        transport("setMuted") { it.setMuted(true) },
        transport("setRepeatMode") { it.setRepeatMode(RepeatMode.One) },
        Transition("completion", playing, { _, engine -> engine.end() }),
        Transition(
            "completion under One while playing",
            { player, engine -> playing(player, engine); player.setRepeatMode(RepeatMode.One) },
            { _, engine -> engine.end() },
        ),
        Transition(
            "completion under One while paused",
            { player, engine -> playing(player, engine); player.pause(); player.setRepeatMode(RepeatMode.One) },
            // A late end: the paused playhead already sits at the end when it is reported.
            { _, engine ->
                engine.position = engine.length
                engine.end()
            },
        ),
        // The completion is queued from inside the seek and found stale: only the calls that handle it are hooked.
        Transition(
            "stale completion",
            { player, engine -> playing(player, engine); engine.endDuringSeek = true },
            { player, _ -> player.seekTo(1_000L) },
            only = setOf("start", "setSpeed"),
        ),
        Transition(
            "poll tick",
            playing,
            { _, _ -> advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS + 1L); runCurrent() },
        ),
        Transition(
            "prepare settings push",
            { player, _ -> player.setPlaybackSpeed(1.25f) },
            { player, _ -> player.prepare(source) },
            only = setOf("setSpeed", "setVolume", "setLooping", "durationMs"),
        ),
        transport("unload") { it.unload() },
        transport("release") { it.release() },
    )

    private val calls: List<Pair<String, (AudioPlayer) -> Unit>> = listOf(
        "play" to { it.play() },
        "pause" to { it.pause() },
        "stop" to { it.stop() },
        "seekTo" to { it.seekTo(2_000L) },
        "seekForward" to { it.seekForward(500L) },
        "seekBackward" to { it.seekBackward(500L) },
        "replay" to { it.replay() },
        "setPlaybackSpeed" to { it.setPlaybackSpeed(1.5f) },
        "setVolume" to { it.setVolume(0.3f) },
        "setMuted" to { it.setMuted(true) },
        "setRepeatMode" to { it.setRepeatMode(RepeatMode.One) },
        "unload" to { it.unload() },
        "release" to { it.release() },
    )

    private fun snapshot(player: AudioPlayer): List<Any> = listOf(
        player.stateFlow.value,
        player.playbackPositionFlow.value,
        player.playbackSpeedFlow.value,
        player.volumeFlow.value,
        player.isMutedFlow.value,
        player.repeatModeFlow.value,
    )

    /**
     * Runs [transition] with [call] made from inside the engine method [inside], or, when [inside] is `null`, right after
     * the transition. Returns what is seen at rest and after one more poll tick, and the engine methods the transition
     * called.
     */
    private fun execute(
        transition: Transition,
        inside: String?,
        call: ((AudioPlayer) -> Unit)?,
        label: String,
    ): Triple<List<Any>, Set<String>, Int> {
        var seen: List<Any> = emptyList()
        var fired = 0
        val called: MutableSet<String> = mutableSetOf()
        runTest(timeout = 60.seconds) {
            val engine = HookEngine()
            val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
            try {
                transition.setUp.invoke(this, player, engine)
                engine.hook = { name: String ->
                    called += name
                    if (call != null && name == inside && fired == 0) {
                        fired++
                        val before: List<Any> = snapshot(player)
                        call(player)
                        assertEquals(before, snapshot(player), "$label: the call ran nested")
                    }
                }
                transition.run.invoke(this, player, engine)
                engine.hook = {}
                if (call != null && inside == null) call(player)
                val atRest: List<Any> = snapshot(player) + listOf(engine.running, engine.disposes)
                engine.position = 6_000L
                advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS + 1L)
                runCurrent()
                seen = atRest + snapshot(player)
                assertEquals(emptyList<String>(), engine.problems, label)
            } finally {
                engine.hook = {}
                player.release()
            }
        }
        return Triple(seen, called, fired)
    }

    @Test
    fun `a call made from inside any engine method of any transition runs right after that transition`() {
        var pairs = 0
        var fires = 0
        for (transition: Transition in transitions) {
            val called: Set<String> = execute(transition, null, null, transition.name).second
            val hooked: Set<String> = transition.only?.let { only: Set<String> -> called.intersect(only) } ?: called
            assertTrue(hooked.isNotEmpty(), "control: ${transition.name} called no engine method")
            for (method: String in hooked) {
                for ((name: String, call: (AudioPlayer) -> Unit) in calls) {
                    val label = "$name from inside $method of ${transition.name}"
                    val after: List<Any> = execute(transition, null, call, "$label (reference)").first
                    val deferred: Triple<List<Any>, Set<String>, Int> = execute(transition, method, call, label)
                    pairs++
                    fires += deferred.third
                    assertEquals(after, deferred.first, label)
                }
            }
        }
        assertTrue(pairs >= 500 && fires >= pairs, "control: $pairs pairs, $fires fires")
    }

    private fun once(inside: String, call: (AudioPlayer, HookEngine) -> Unit, check: (AudioPlayer, HookEngine) -> Unit) =
        runTest(timeout = 60.seconds) {
            val engine = HookEngine()
            val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
            try {
                playing(player, engine)
                var fired = 0
                engine.hook = { name: String ->
                    if (name == inside && fired == 0) {
                        fired++
                        call(player, engine)
                    }
                }
                if (inside == "pause") player.pause() else player.setVolume(0.5f)
                assertEquals(1, fired, "control: the engine called back")
                check(player, engine)
                assertEquals(emptyList<String>(), engine.problems)
            } finally {
                engine.hook = {}
                engine.releaseFailure = null
                player.release()
            }
        }

    @Test
    fun `a report and a call made from inside one engine method take effect in that order`() = once(
        inside = "setVolume",
        call = { player, engine ->
            engine.end()
            player.play()
        },
        check = { player, engine ->
            assertEquals(PlayerState.Playing(duration = 10_000L, currentPosition = 0L), player.stateFlow.value)
            assertTrue(engine.running)
        },
    )

    @Test
    fun `a play queued behind a release made from inside an engine method does nothing`() = once(
        inside = "setVolume",
        call = { player, _ ->
            player.release()
            player.play()
        },
        check = { player, engine ->
            assertEquals(PlayerState.Idle, player.stateFlow.value)
            assertEquals(false, engine.running)
            assertEquals(1, engine.disposes)
        },
    )

    @Test
    fun `a deferred release that throws leaves the outer call normal and the player disposed`() = once(
        inside = "pause",
        call = { player, engine ->
            engine.releaseFailure = IllegalStateException("release")
            player.release()
        },
        check = { player, engine ->
            assertEquals(PlayerState.Idle, player.stateFlow.value)
            assertEquals(0L, player.playbackPositionFlow.value)
            assertEquals(1, engine.disposes)
        },
    )

    @Test
    fun `setters and a seek made from the release of a prepare cancelled at entry reach no freed engine`() =
        runTest(timeout = 60.seconds) {
            val engine = HookEngine()
            val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
            try {
                playing(player, engine)
                player.pause()
                var freed = false
                val afterRelease: MutableList<String> = mutableListOf()
                engine.hook = { name: String ->
                    if (freed) {
                        afterRelease += name
                    } else if (name == "release") {
                        freed = true
                        player.setRepeatMode(RepeatMode.One)
                        player.seekTo(1_000L)
                        player.setVolume(0.5f)
                        player.setPlaybackSpeed(1.5f)
                    }
                }
                val cancelled: Job = launch(start = CoroutineStart.UNDISPATCHED) {
                    coroutineContext.cancel()
                    player.prepare(source)
                }
                cancelled.join()
                runCurrent()
                assertTrue(freed, "control: the cancelled prepare released the source")
                assertEquals(emptyList<String>(), afterRelease, "engine calls on the freed source")
                assertEquals(PlayerState.Idle, player.stateFlow.value)
                assertEquals(0L, player.playbackPositionFlow.value)
                assertEquals(RepeatMode.One, player.repeatModeFlow.value, "control: the call ran")
                assertEquals(0.5f, player.volumeFlow.value, "control: the call ran")
                assertEquals(1.5f, player.playbackSpeedFlow.value, "control: the call ran")
                assertEquals(emptyList<String>(), engine.problems)
            } finally {
                engine.hook = {}
                player.release()
            }
        }

    @Test
    fun `a seeded walk of an engine calling back from any method stays consistent at rest`() {
        val found: MutableList<String> = mutableListOf()
        var reactions = 0
        var playingChecks = 0
        var restingChecks = 0
        for (seed: Long in 1L..300L) {
            runTest(timeout = 60.seconds) {
                val random = Random(seed)
                val engine = HookEngine()
                val timers = CountingDispatcherAdvP4(StandardTestDispatcher(testScheduler))
                val config = AudioPlayerConfig(positionUpdateIntervalMs = 100L, loadTimeout = 200.milliseconds)
                val player: AudioPlayer = createAudioPlayer(engine, config, timers)
                val jobs: MutableList<Job> = mutableListOf()
                var budget = 0
                val trace: MutableList<String> = mutableListOf()

                fun prepare(label: String, cancelAtEntry: Boolean) {
                    val next: AudioSource = AudioSource.Remote("https://example.test/$label.mp3")
                    jobs += backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        if (cancelAtEntry) coroutineContext[Job]?.cancel()
                        player.prepare(next)
                    }
                }

                engine.hook = react@{ name: String ->
                    if (budget <= 0 || random.nextInt(100) >= 8) return@react
                    budget--
                    reactions++
                    val op: Int = random.nextInt(calls.size + 3)
                    trace += "<$name:$op>"
                    when {
                        op < calls.size -> if (calls[op].first != "release" || random.nextInt(6) == 0) calls[op].second(player)
                        op == calls.size -> engine.endInContract()
                        op == calls.size + 1 -> engine.sink?.onFailed(IllegalStateException("walk"))
                        else -> engine.sink?.onBufferingChanged(random.nextBoolean())
                    }
                }
                try {
                    for (step: Int in 0 until 40) {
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
                            12 -> if (engine.running) engine.end()
                            13 -> jobs.randomOrNull(random)?.cancel()
                            14 -> if (random.nextInt(4) == 0) player.release()
                            else -> advanceTimeBy(random.nextLong(1L, 350L))
                        }
                        runCurrent()
                        advanceTimeBy(350L)
                        runCurrent()
                        val state: PlayerState = player.stateFlow.value
                        val before: Int = timers.armed.value
                        advanceTimeBy(250L)
                        runCurrent()
                        val settled: PlayerState = player.stateFlow.value
                        val label = "seed $seed step $step state $settled trace ${trace.takeLast(8)}"
                        if (engine.problems.isNotEmpty()) found += "$label: ${engine.problems}"
                        if (engine.disposes > 1) found += "$label: disposed ${engine.disposes} times"
                        if (settled is PlayerState.Playing) {
                            playingChecks++
                            if (!engine.running) found += "$label: Playing over a stopped engine"
                            if (timers.armed.value == before) found += "$label: Playing without a poll"
                        } else {
                            restingChecks++
                            if (settled == state && settled != PlayerState.Preparing && engine.loads == 0 &&
                                timers.armed.value != before
                            ) {
                                found += "$label: poll armed while not playing"
                            }
                            if (engine.running && settled !is PlayerState.Error && settled != PlayerState.Preparing) {
                                found += "$label: resting state over a running engine"
                            }
                        }
                        if (settled == PlayerState.Idle && player.playbackPositionFlow.value != 0L) {
                            found += "$label: Idle at ${player.playbackPositionFlow.value}"
                        }
                        if (found.isNotEmpty()) break
                    }
                } finally {
                    engine.hook = {}
                    player.release()
                    runCurrent()
                    if (engine.disposes != 1) found += "seed $seed: disposed ${engine.disposes} times after release"
                }
            }
            if (found.size > 12) break
        }
        assertTrue(found.isEmpty(), found.take(12).joinToString("\n"))
        assertTrue(
            reactions > 500 && playingChecks > 100 && restingChecks > 200,
            "control: $reactions $playingChecks $restingChecks",
        )
    }
}
