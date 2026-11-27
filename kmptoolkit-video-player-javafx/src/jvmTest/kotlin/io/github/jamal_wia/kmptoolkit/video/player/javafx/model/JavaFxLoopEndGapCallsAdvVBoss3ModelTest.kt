package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeEvents
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Unit V boss 3: a call the app makes as a looping clip wraps, which reaches the FX thread after JavaFX's deciding task (the
 * restart seek of the next cycle) and before the end-of-media handler that task posts.
 *
 * JavaFX decides loop-or-end in one FX task and posts the end handler as a later one (`FxPlayback.loopingAtDecision` KDoc; the
 * end of a single cycle is modelled that way by `TimeModel.reachEnd`). `LoopModel.endCycle` delivers the handler of a wrap inline,
 * inside the deciding task, so no call can land in that gap; [EndTap] restores the real order for the wrap by holding the
 * handler and posting it as a later task, after the app's call (a call from another thread posted while the deciding task was
 * queued or running lands in front of the handler JavaFX posts from it).
 *
 * Contract: core docs/kmptoolkit-video-player/03-guide.md "Looping" (`Completed` is never reached in `RepeatMode.One`);
 * docs/kmptoolkit-video-player-javafx/05-platform-notes.md, "Playback speed" (a resume plays at the speed asked for, and the
 * engine keeps every rate write out of the measured freeze windows) and "Seeking" (the position reports the requested one).
 *
 * The calls here (a pause, a stop, a plain seek at normal speed) are the ones the engine handles in that gap; the speed and
 * the seek at a speed are pinned separately. Every test runs once in the gap and once right after the handler (control).
 */
class JavaFxLoopEndGapCallsAdvVBoss3ModelTest {

    /** Holds the end-of-media handler of the next wrap, so the test posts it as a later FX task. */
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

    private class Rig(
        val engine: JavaFxVideoEngine,
        val composed: ComposedPlayer,
        val tap: EndTap,
    ) {
        val native: ScriptedNativePlayer get() = composed.player
        var wrapAtMs: Double = Double.NaN
    }

    private fun FxModelScope.rig(clipMs: Double, body: Rig.() -> Unit) {
        val backend: ComposedBackend = composeAll(ScriptedBackend(host, clip = ClipModel(durationMs = clipMs)))
        val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
        load(engine, VideoSource.Asset(TestClip.ASSET))
        try {
            val composed: ComposedPlayer = backend.last
            val tap = EndTap(checkNotNull(composed.player.events) { "the player has no listener" })
            composed.player.setEvents(tap)
            val rig = Rig(engine, composed, tap)
            composed.loop.onWrap {
                if (rig.wrapAtMs.isNaN()) {
                    rig.wrapAtMs = host.elapsedNanos / NANOS_PER_MS
                    tap.holdNext = true
                }
            }
            rig.body()
        } finally {
            engine.release()
            advanceBy(50)
        }
    }

    /**
     * Drives the clip to its first wrap (the deciding task has run, its handler is held), then makes [call] from another thread
     * (queued) and posts the held handler behind it ([inGap]) or in front of it (control).
     */
    private fun FxModelScope.wrapThen(rig: Rig, inGap: Boolean, call: () -> Unit) {
        var steps = 0
        while (rig.tap.held == null) {
            check(steps++ < MAX_STEPS) { "the first wrap did not come ($host)\n${rig.native.log.tail()}" }
            check(step()) { "the host ran dry before the first wrap ($host)" }
        }
        val handler: () -> Unit = checkNotNull(rig.tap.held)
        rig.tap.held = null
        if (inGap) {
            call()
            host.postLater(handler)
        } else {
            var handled = false
            host.postLater {
                handler()
                handled = true
            }
            var taken = 0
            while (!handled) {
                check(taken++ < MAX_STEPS && step()) { "the held end handler never ran ($host)" }
            }
            call()
        }
    }

    private fun FxModelScope.assertHealthy(rig: Rig, what: String, speed: Double) {
        check(!rig.composed.hazards.frozen) { "$what: the decoder froze at ${rig.composed.hazards.frozenAtMs} ms\n${rig.native.log.tail(30)}" }
        check(rig.composed.hazards.effectiveRate == speed) {
            "$what: the decoder runs at ${rig.composed.hazards.effectiveRate}, not $speed\n${rig.native.log.tail(30)}"
        }
    }

    private fun pauseCase(inGap: Boolean, stop: Boolean): String? = runCatching {
        fxModel {
            rig(CLIP_MS) {
                val listener = Completions()
                engine.setListener(listener)
                engine.setLooping(true)
                engine.setSpeed(SPEED)
                engine.seekTo(START_MS)
                engine.start()
                advanceBy(SETTLE_MS)
                check(composed.hazards.effectiveRate == SPEED.toDouble()) { "control: not at the speed before the wrap\n${native.log.tail()}" }
                wrapThen(this, inGap) {
                    engine.pause()
                    if (stop) engine.seekTo(0L)
                }
                advanceBy(PAUSED_MS)
                val paused: Double = native.positionMs
                advanceBy(PAUSED_MS)
                check(native.positionMs == paused) { "the playhead moved while paused: $paused, then ${native.positionMs}" }
                if (stop) check(engine.positionMs() == 0L) { "after stop() the engine reads ${engine.positionMs()}" }
                engine.start()
                advanceBy(RESUME_MS)
                check(native.positionMs > paused) { "playback did not go on after the resume (${native.positionMs})\n${native.log.tail()}" }
                assertHealthy(this, "after the resume", SPEED.toDouble())
                check(listener.completed == 0) { "a looping clip was reported Completed" }
            }
        }
    }.exceptionOrNull()?.let { "[pause stop=$stop inGap=$inGap] ${it.message}" }

    private fun plainSeekCase(inGap: Boolean): String? = runCatching {
        fxModel {
            rig(LONG_CLIP_MS) {
                val listener = Completions()
                engine.setListener(listener)
                engine.setLooping(true)
                engine.seekTo(LONG_START_MS)
                engine.start()
                advanceBy(SETTLE_MS)
                wrapThen(this, inGap) { engine.seekTo(SEEK_AT_WRAP_MS) }
                check(engine.positionMs() == SEEK_AT_WRAP_MS) { "the engine does not report the seek's target: ${engine.positionMs()}" }
                advanceBy(RESUME_MS)
                check(native.positionMs > SEEK_AT_WRAP_MS && native.positionMs < LONG_CLIP_MS) {
                    "playback did not go on from the target (${native.positionMs})\n${native.log.tail()}"
                }
                assertHealthy(this, "after the seek", 1.0)
                check(listener.completed == 0) { "a looping clip was reported Completed" }
            }
        }
    }.exceptionOrNull()?.let { "[plain seek inGap=$inGap] ${it.message}" }

    private class Completions : io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener {
        var completed: Int = 0
        override fun onCompleted() {
            completed++
        }

        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
        override fun onVideoSizeChanged(size: io.github.jamal_wia.kmptoolkit.video.player.VideoSize?) = Unit
    }

    @Test
    fun `a pause as a looping clip wraps holds still and the resume plays on at the speed`() {
        assertEquals(listOf<String?>(null, null), listOf(pauseCase(inGap = false, stop = false), pauseCase(inGap = true, stop = false)))
    }

    @Test
    fun `a stop as a looping clip wraps rewinds and the resume plays on at the speed`() {
        assertEquals(listOf<String?>(null, null), listOf(pauseCase(inGap = false, stop = true), pauseCase(inGap = true, stop = true)))
    }

    @Test
    fun `a seek at normal speed as a looping clip wraps plays on from the target without a completion`() {
        assertEquals(listOf<String?>(null, null), listOf(plainSeekCase(inGap = false), plainSeekCase(inGap = true)))
    }

    private companion object {
        const val NANOS_PER_MS: Double = 1_000_000.0
        const val MAX_STEPS: Int = 200_000

        const val CLIP_MS: Double = 10_000.0
        const val START_MS: Long = 7_500L
        const val SPEED: Float = 2f
        const val SETTLE_MS: Long = 1_000L
        const val PAUSED_MS: Long = 300L
        const val RESUME_MS: Long = 1_500L

        const val LONG_CLIP_MS: Double = 10_000.0
        const val LONG_START_MS: Long = 8_000L
        const val SEEK_AT_WRAP_MS: Long = 3_000L
    }
}
