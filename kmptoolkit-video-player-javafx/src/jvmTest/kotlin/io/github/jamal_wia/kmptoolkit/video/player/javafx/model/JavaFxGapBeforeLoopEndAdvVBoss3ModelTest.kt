package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeEvents
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import kotlin.test.Ignore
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
 * Contract: docs/kmptoolkit-video-player-javafx/05-platform-notes.md, "Playback speed": "A speed given to a playing clip within
 * about 300 ms of a seek (..., or the wrap of a looping clip, which restarts with a native seek) is not written at once", and
 * "After a loop wrap the speed is given again as one change once the playhead has wrapped and moved about 200 ms (counted the
 * same way), and no sooner than 300 ms after a seek made meanwhile ... the speed is never lost for a clip whose cycle outlasts
 * that wait."
 *
 * Every test runs the same call once in the gap and once right after the handler (the control order, the one the model's
 * inline delivery always produces).
 */
class JavaFxGapBeforeLoopEndAdvVBoss3ModelTest {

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

    /** One case; returns its failure, or null. */
    private fun speedCase(inGap: Boolean): String? = runCatching {
        fxModel {
            rig(CLIP_MS) {
                engine.setLooping(true)
                engine.seekTo(START_MS)
                engine.start()
                engine.setSpeed(1f)
                wrapThen(this, inGap) { engine.setSpeed(SPEED) }
                advanceBy(OBSERVE_MS)
                // Control: the wrap happened and the speed was asked for while playing.
                check(!wrapAtMs.isNaN()) { "control: no wrap" }
                val given: NativeCallEntry? = native.log.calls(NativeCall.SET_RATE)
                    .firstOrNull { it.effective && it.arg == SPEED.toDouble() && it.tMs >= wrapAtMs }
                val failures: MutableList<String> = mutableListOf()
                if (given == null) {
                    failures += "the speed $SPEED never reached the property after the wrap"
                } else if (given.tMs - wrapAtMs < HazardConfig.DEFAULT_SEEK_RUN_MS - ROUNDING_MS) {
                    failures += "the speed $SPEED was written ${given.tMs - wrapAtMs} ms after the wrap's native seek, " +
                        "inside the 300 ms the docs keep a rate write away from it"
                }
                if (composed.hazards.frozen) failures += "the decoder froze at ${composed.hazards.frozenAtMs} ms"
                if (composed.hazards.effectiveRate != SPEED.toDouble()) {
                    failures += "the decoder runs at ${composed.hazards.effectiveRate}, not $SPEED"
                }
                check(failures.isEmpty()) { failures.joinToString("; ") + "\n${native.log.tail(30)}" }
            }
        }
    }.exceptionOrNull()?.let { "[speed, inGap=$inGap] ${it.message}" }

    private fun seekCase(inGap: Boolean): String? = runCatching {
        fxModel {
            rig(LONG_CLIP_MS) {
                engine.setLooping(true)
                engine.setSpeed(SPEED_TWO)
                engine.seekTo(LONG_START_MS)
                engine.start()
                // Settle the start at the speed, so the speed is in force before the wrap (control below).
                advanceBy(SETTLE_MS)
                check(composed.hazards.effectiveRate == SPEED_TWO.toDouble()) {
                    "control: the decoder runs at ${composed.hazards.effectiveRate} before the wrap\n${native.log.tail()}"
                }
                wrapThen(this, inGap) { engine.seekTo(SEEK_AT_WRAP_MS) }
                advanceBy(SPEED_BACK_BOUND_MS)
                val position: Double = native.positionMs
                // Control: the seek was applied (the playhead is past the target, short of the next wrap).
                check(position >= SEEK_AT_WRAP_MS && composed.loop.cycle == 2) {
                    "control: the playhead is at $position in cycle ${composed.loop.cycle}\n${native.log.tail()}"
                }
                check(composed.hazards.effectiveRate == SPEED_TWO.toDouble()) {
                    "$SPEED_BACK_BOUND_MS ms after a seek to $SEEK_AT_WRAP_MS made as the looping clip wrapped the decoder " +
                        "still plays at ${composed.hazards.effectiveRate}, not $SPEED_TWO (playhead $position of $LONG_CLIP_MS; " +
                        "the speed comes back only after the next wrap)\n${native.log.tail(30)}"
                }
            }
        }
    }.exceptionOrNull()?.let { "[seek, inGap=$inGap] ${it.message}" }

    @Test
    fun `a speed given as a looping clip wraps is not written inside the seek window of the wrap`() {
        val control: String? = speedCase(inGap = false)
        assertEquals(null, control, "control (the call right after the end handler) failed")
        assertEquals(null, speedCase(inGap = true))
    }

    @Ignore(
        "pre-existing in the JavaFX engine, not yet fixed: a seek past the middle of the clip made between JavaFX's loop decision " +
            "and its end handler holds a speed other than 1 back until the next wrap",
    )
    @Test
    fun `a seek made as a looping clip wraps does not hold the speed back for the rest of the cycle`() {
        val control: String? = seekCase(inGap = false)
        assertEquals(null, control, "control (the seek right after the end handler) failed")
        assertEquals(null, seekCase(inGap = true))
    }

    private companion object {
        const val NANOS_PER_MS: Double = 1_000_000.0
        const val ROUNDING_MS: Double = 0.001
        const val MAX_STEPS: Int = 200_000

        const val CLIP_MS: Double = 3_000.0
        const val START_MS: Long = 2_000L
        const val SPEED: Float = 3f
        const val OBSERVE_MS: Long = 1_000L

        const val LONG_CLIP_MS: Double = 10_000.0
        const val LONG_START_MS: Long = 7_000L
        const val SPEED_TWO: Float = 2f
        const val SETTLE_MS: Long = 1_000L
        const val SEEK_AT_WRAP_MS: Long = 7_000L
        const val SPEED_BACK_BOUND_MS: Long = 1_500L
    }
}
