package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeEvents
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Unit V boss 4: seeded sequences of calls made as a looping clip wraps, landing between JavaFX's deciding task (the
 * restart seek of the next cycle, where 7.0.0 stamps the restart, D-41) and the end-of-media handler that task posts.
 *
 * JavaFX's `handleFinish` changes `currentCount`, posts the end handler with `Platform.runLater` and then seeks to the start
 * time, all in one FX task (OpenJFX `MediaPlayer`), so a call posted from another thread while that task waited lands in front
 * of the handler. `LoopModel.endCycle` delivers the handler inline; [EndTap] holds it and posts it behind the calls.
 *
 * Contract: docs/kmptoolkit-video-player-javafx/05-platform-notes.md, "Playback speed" (the engine keeps every rate write out
 * of the measured freeze windows; a speed given to a playing clip within about 300 ms of the wrap of a looping clip is not
 * written at once; after a loop wrap the speed is given again and is never lost for a clip whose cycle outlasts that wait; a
 * pause meanwhile keeps the speed for the next start) and "Looping" (`Completed` is never reported while looping is on). The
 * sequences leave out the two KNOWN shapes: a seek past the middle of the clip in the gap at a speed (VB3-2) and a seek made
 * before the deciding task (the looping twin of VB1-1).
 *
 * Every sequence also runs in the control order (the same calls right after the handler).
 */
class JavaFxWrapGapFuzzAdvVBoss4ModelTest {

    private class EndTap(private val real: NativeEvents) : NativeEvents by real {
        var holdNext: Boolean = false
        var held: (() -> Unit)? = null

        override fun onEndOfMedia() {
            if (holdNext) {
                holdNext = false
                held = { real.onEndOfMedia() }
            } else {
                real.onEndOfMedia()
            }
        }
    }

    private class Completions : VideoPlaybackEngineListener {
        var completed: Int = 0
        override fun onCompleted() {
            completed++
        }

        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
        override fun onVideoSizeChanged(size: VideoSize?) = Unit
    }

    private sealed class Call {
        data class Speed(val speed: Float) : Call()
        object Pause : Call() {
            override fun toString(): String = "Pause"
        }

        object Start : Call() {
            override fun toString(): String = "Start"
        }

        data class Seek(val ms: Long) : Call()
        data class Looping(val on: Boolean) : Call()
    }

    private fun sequence(random: Random): List<Call> {
        val count: Int = 1 + random.nextInt(MAX_CALLS)
        return List(count) {
            when (random.nextInt(CALL_KINDS)) {
                0, 1 -> Call.Speed(SPEEDS[random.nextInt(SPEEDS.size)])
                2 -> Call.Pause
                3 -> Call.Start
                4 -> Call.Seek(SEEK_TARGETS[random.nextInt(SEEK_TARGETS.size)])
                else -> Call.Looping(random.nextBoolean())
            }
        }
    }

    /** One run; returns its failure, or null. */
    private fun run(seed: Long, before: Float, calls: List<Call>, inGap: Boolean): String? = runCatching {
        fxModel(seed = seed) {
            val backend: ComposedBackend = composeAll(ScriptedBackend(host, clip = ClipModel(durationMs = CLIP_MS)))
            val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
            load(engine, VideoSource.Asset(TestClip.ASSET))
            try {
                val composed: ComposedPlayer = backend.last
                val native: ScriptedNativePlayer = composed.player
                val tap = EndTap(checkNotNull(native.events) { "the player has no listener" })
                native.setEvents(tap)
                var wrapped = false
                composed.loop.onWrap {
                    if (!wrapped) {
                        wrapped = true
                        tap.holdNext = true
                    }
                }
                val listener = Completions()
                engine.setListener(listener)
                engine.setLooping(true)
                engine.setSpeed(before)
                engine.seekTo(START_MS)
                engine.start()
                advanceBy(SETTLE_MS)
                check(composed.hazards.effectiveRate == before.toDouble()) {
                    "control: the decoder runs at ${composed.hazards.effectiveRate} before the wrap, not $before\n${native.log.tail()}"
                }
                var steps = 0
                while (tap.held == null) {
                    check(steps++ < MAX_STEPS && step()) { "the first wrap did not come ($host)" }
                }
                val handler: () -> Unit = checkNotNull(tap.held)
                tap.held = null
                var playing = true
                var looping = true
                var speed: Float = before
                val apply: (Call) -> Unit = { call: Call ->
                    when (call) {
                        is Call.Speed -> {
                            engine.setSpeed(call.speed)
                            speed = call.speed
                        }
                        Call.Pause -> {
                            engine.pause()
                            playing = false
                        }
                        Call.Start -> {
                            engine.start()
                            playing = true
                        }
                        is Call.Seek -> engine.seekTo(call.ms)
                        is Call.Looping -> {
                            engine.setLooping(call.on)
                            looping = call.on
                        }
                    }
                }
                if (inGap) {
                    calls.forEach(apply)
                    host.postLater(handler)
                } else {
                    var handled = false
                    host.postLater {
                        handler()
                        handled = true
                    }
                    var taken = 0
                    while (!handled) check(taken++ < MAX_STEPS && step()) { "the held end handler never ran ($host)" }
                    calls.forEach(apply)
                }
                advanceBy(GAP_SETTLE_MS)
                val expectCompleted: Int = if (!looping) 1 else 0
                // A looping clip switched off in the gap ends (pinned by CycleDecisionD2Boss3FixModelTest); a switch-off after the
                // handler only takes effect at the next end, which is not reached here.
                val completedNow: Int = listener.completed
                if (inGap) {
                    check(completedNow == expectCompleted) { "completions $completedNow, expected $expectCompleted" }
                } else {
                    check(completedNow == 0) { "completions $completedNow after the handler ran first" }
                }
                if (!playing || completedNow > 0) engine.start()
                advanceBy(OBSERVE_MS)
                check(!composed.hazards.frozen) {
                    "the decoder froze at ${composed.hazards.frozenAtMs} ms: ${composed.hazards.violations}\n${native.log.tail(30)}"
                }
                check(composed.hazards.violations.isEmpty()) { "rate writes in a freeze window: ${composed.hazards.violations}" }
                check(composed.hazards.effectiveRate == speed.toDouble()) {
                    "$OBSERVE_MS ms after the resume the decoder runs at ${composed.hazards.effectiveRate}, not the speed asked " +
                        "for, $speed (playhead ${native.positionMs}, cycle ${composed.loop.cycle})\n${native.log.tail(30)}"
                }
                val at: Double = native.positionMs
                advanceBy(MOVE_MS)
                check(native.positionMs > at) { "the playhead stands at $at" }
            } finally {
                engine.release()
                advanceBy(50)
            }
        }
    }.exceptionOrNull()?.let { "seed=$seed before=$before calls=$calls inGap=$inGap: ${it.message}" }

    @Test
    fun `seeded call sequences in the wrap gap keep the speed and never freeze`() {
        val failures: MutableList<String> = mutableListOf()
        val controlFailures: MutableList<String> = mutableListOf()
        var cases = 0
        for (seed: Long in 1L..CASES) {
            val random = Random(seed)
            val before: Float = if (random.nextBoolean()) 1f else 2f
            val calls: List<Call> = sequence(random)
            cases++
            run(seed, before, calls, inGap = false)?.let { controlFailures += it }
            run(seed, before, calls, inGap = true)?.let { failures += it }
        }
        assertEquals(CASES.toInt(), cases, "control: every seed ran")
        assertEquals(emptyList(), controlFailures, "control order failures (${controlFailures.size})")
        assertEquals(emptyList(), failures, "gap order failures (${failures.size} of $cases)")
    }

    /** Short clip, every one of [gaps] wraps with its own calls in the gap; checks the freeze windows and that playback goes on. */
    private fun runShort(seed: Long, gaps: Int, random: Random): String? = runCatching {
        fxModel(seed = seed) {
            val backend: ComposedBackend = composeAll(ScriptedBackend(host, clip = ClipModel(durationMs = SHORT_CLIP_MS)))
            val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
            load(engine, VideoSource.Asset(TestClip.ASSET))
            val plan: MutableList<List<Call>> = mutableListOf()
            try {
                val composed: ComposedPlayer = backend.last
                val native: ScriptedNativePlayer = composed.player
                val tap = EndTap(checkNotNull(native.events) { "the player has no listener" })
                native.setEvents(tap)
                composed.loop.onWrap { tap.holdNext = true }
                val listener = Completions()
                engine.setListener(listener)
                engine.setLooping(true)
                engine.setSpeed(SPEEDS[random.nextInt(SPEEDS.size)])
                engine.start()
                var playing = true
                for (gap: Int in 0 until gaps) {
                    var steps = 0
                    while (tap.held == null) {
                        check(steps++ < MAX_STEPS && step()) { "wrap ${gap + 1} did not come ($host) plan=$plan\n${native.log.tail(30)}" }
                    }
                    val handler: () -> Unit = checkNotNull(tap.held)
                    tap.held = null
                    val calls: List<Call> = sequence(random).filter { it !is Call.Looping && it !is Call.Seek }
                    plan += calls
                    for (call: Call in calls) {
                        when (call) {
                            is Call.Speed -> engine.setSpeed(call.speed)
                            Call.Pause -> {
                                engine.pause()
                                playing = false
                            }
                            Call.Start -> {
                                engine.start()
                                playing = true
                            }
                            else -> Unit
                        }
                    }
                    host.postLater(handler)
                    advanceBy(GAP_SETTLE_MS)
                    if (!playing) {
                        engine.start()
                        playing = true
                    }
                }
                advanceBy(OBSERVE_MS)
                check(listener.completed == 0) { "a looping clip completed" }
                check(!composed.hazards.frozen) {
                    "the decoder froze at ${composed.hazards.frozenAtMs} ms: ${composed.hazards.violations}\n${native.log.tail(40)}"
                }
                check(composed.hazards.violations.isEmpty()) { "rate writes in a freeze window: ${composed.hazards.violations}" }
                val at: Double = native.positionMs
                advanceBy(MOVE_MS)
                check(native.positionMs != at) { "the playhead stands at $at" }
            } finally {
                engine.release()
                advanceBy(50)
            }
        }
    }.exceptionOrNull()?.let { "seed=$seed gaps=$gaps: ${it.message}" }

    @Test
    fun `calls in the gaps of several wraps in a row of a short loop never freeze it`() {
        val failures: MutableList<String> = mutableListOf()
        var cases = 0
        for (seed: Long in 1L..SHORT_CASES) {
            val random = Random(seed * 7919L)
            cases++
            runShort(seed, gaps = 2 + random.nextInt(3), random = random)?.let { failures += it }
        }
        assertEquals(SHORT_CASES.toInt(), cases, "control: every seed ran")
        assertEquals(emptyList(), failures, "failures (${failures.size} of $cases)")
    }

    private companion object {
        const val CASES: Long = 400L
        const val SHORT_CASES: Long = 200L
        const val SHORT_CLIP_MS: Double = 3_000.0
        const val MAX_CALLS: Int = 5
        const val CALL_KINDS: Int = 6
        const val MAX_STEPS: Int = 200_000
        val SPEEDS: List<Float> = listOf(1f, 1.5f, 2f, 3f)
        val SEEK_TARGETS: List<Long> = listOf(500L, 1_000L, 2_000L)

        const val CLIP_MS: Double = 10_000.0
        const val START_MS: Long = 8_500L
        const val SETTLE_MS: Long = 600L
        const val GAP_SETTLE_MS: Long = 50L
        const val OBSERVE_MS: Long = 2_000L
        const val MOVE_MS: Long = 200L
    }
}
