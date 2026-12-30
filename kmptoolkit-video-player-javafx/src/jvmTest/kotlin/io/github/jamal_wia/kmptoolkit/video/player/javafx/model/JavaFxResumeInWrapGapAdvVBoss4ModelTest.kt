package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeEvents
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Unit V boss 4: a `pause()` and a `play()` (engine `start()`) that both reach the FX thread as a looping clip wraps, after
 * JavaFX's deciding task (OpenJFX `MediaPlayer.handleFinish`: `currentCount` changes, the end handler is posted with
 * `Platform.runLater`, then `loopPlayback()` seeks to the start time) and before the end handler that task posted.
 * `LoopModel.endCycle` delivers the handler inline; [EndTap] holds it and posts it behind the calls.
 *
 * Contract: docs/kmptoolkit-video-player-javafx/05-platform-notes.md, "Playback speed": "When no seek is pending and the
 * playhead is further on, or a looping clip is paused where its loop restarted, with no seek since, however long ago (the
 * native playhead stands at the start where JavaFX's own restart seek put it, and a seek of the engine's own on that state,
 * with the rate change after it, held the macOS playhead still in about one resume in ten), a resume at a speed other than 1
 * ... plays from exactly where it was paused with no native seek". The 7.0.0 fix of VB3-1 (D-41) stamps JavaFX's restart in
 * the deciding task for the speed; this checks the loop-restart state of the resume in the same gap.
 *
 * The control runs the same calls with the handler first (pause, handler, start).
 */
class JavaFxResumeInWrapGapAdvVBoss4ModelTest {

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

    /** One case; returns its failure, or null. */
    private fun resumeCase(inGap: Boolean): String? = runCatching {
        fxModel {
            val backend: ComposedBackend = composeAll(ScriptedBackend(host, clip = ClipModel(durationMs = CLIP_MS)))
            val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
            load(engine, VideoSource.Asset(TestClip.ASSET))
            try {
                val composed: ComposedPlayer = backend.last
                val native: ScriptedNativePlayer = composed.player
                val tap = EndTap(checkNotNull(native.events) { "the player has no listener" })
                native.setEvents(tap)
                var wrapAtMs: Double = Double.NaN
                composed.loop.onWrap {
                    if (wrapAtMs.isNaN()) {
                        wrapAtMs = host.elapsedNanos / NANOS_PER_MS
                        tap.holdNext = true
                    }
                }
                engine.setLooping(true)
                engine.setSpeed(SPEED)
                engine.seekTo(START_MS)
                engine.start()
                advanceBy(SETTLE_MS)
                check(composed.hazards.effectiveRate == SPEED.toDouble()) {
                    "control: the decoder runs at ${composed.hazards.effectiveRate} before the wrap\n${native.log.tail()}"
                }
                var steps = 0
                while (tap.held == null) check(steps++ < MAX_STEPS && step()) { "the first wrap did not come ($host)" }
                val handler: () -> Unit = checkNotNull(tap.held)
                tap.held = null
                // VideoPlayer.pause() makes engine.pause(); VideoPlayer.play() from Paused makes engine.start() and then
                // engine.setSpeed(speed) (EngineVideoPlayer.playLocked).
                if (inGap) {
                    engine.pause()
                    engine.start()
                    engine.setSpeed(SPEED)
                    host.postLater(handler)
                } else {
                    engine.pause()
                    var handled = false
                    host.postLater {
                        handler()
                        handled = true
                    }
                    var taken = 0
                    while (!handled) check(taken++ < MAX_STEPS && step()) { "the held end handler never ran ($host)" }
                    engine.start()
                    engine.setSpeed(SPEED)
                }
                advanceBy(OBSERVE_MS)
                // Control: the wrap came, and the resume plays on at the speed.
                check(!wrapAtMs.isNaN()) { "control: no wrap" }
                check(composed.loop.cycle == 2 && native.positionMs > 0.0) {
                    "control: playback did not go on in the second cycle (cycle ${composed.loop.cycle}, ${native.positionMs})"
                }
                check(!composed.hazards.frozen && composed.hazards.effectiveRate == SPEED.toDouble()) {
                    "control: the resume does not play at $SPEED (${composed.hazards.effectiveRate}, frozen=${composed.hazards.frozen})"
                }
                val seeks: List<NativeCallEntry> = native.log.calls(NativeCall.SEEK).filter { it.tMs >= wrapAtMs }
                check(seeks.isEmpty()) {
                    "the resume of a looping clip paused where its loop restarted issued a native seek: $seeks\n${native.log.tail(30)}"
                }
            } finally {
                engine.release()
                advanceBy(50)
            }
        }
    }.exceptionOrNull()?.let { "[inGap=$inGap] ${it.message}" }

    @Test
    fun `a pause and a play made as a looping clip wraps resume with no native seek`() {
        assertEquals(null, resumeCase(inGap = false), "control (pause, end handler, play) failed")
        assertEquals(null, resumeCase(inGap = true))
    }

    /**
     * The same gap, with the speed set while paused (`setPlaybackSpeed()` on a paused player, a write while not playing) before
     * the play. Docs, same section: "A `play()` that follows a rate written while the player was not playing within about 200 ms
     * waits for the rest of those 200 ms on every resume path but one", the exception being a play near the start "that is not a
     * resume from the point where a loop restarted".
     */
    private fun idleCase(inGap: Boolean): String? = runCatching {
        fxModel {
            val backend: ComposedBackend = composeAll(ScriptedBackend(host, clip = ClipModel(durationMs = CLIP_MS)))
            val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
            load(engine, VideoSource.Asset(TestClip.ASSET))
            try {
                val composed: ComposedPlayer = backend.last
                val native: ScriptedNativePlayer = composed.player
                val tap = EndTap(checkNotNull(native.events) { "the player has no listener" })
                native.setEvents(tap)
                var wrapAtMs: Double = Double.NaN
                composed.loop.onWrap {
                    if (wrapAtMs.isNaN()) {
                        wrapAtMs = host.elapsedNanos / NANOS_PER_MS
                        tap.holdNext = true
                    }
                }
                engine.setLooping(true)
                engine.setSpeed(SPEED)
                engine.seekTo(START_MS)
                engine.start()
                advanceBy(SETTLE_MS)
                var steps = 0
                while (tap.held == null) check(steps++ < MAX_STEPS && step()) { "the first wrap did not come ($host)" }
                val handler: () -> Unit = checkNotNull(tap.held)
                tap.held = null
                // VideoPlayer.pause(), VideoPlayer.setPlaybackSpeed() while Paused, VideoPlayer.play().
                if (inGap) {
                    engine.pause()
                    engine.setSpeed(PAUSED_SPEED)
                    engine.start()
                    engine.setSpeed(PAUSED_SPEED)
                    host.postLater(handler)
                } else {
                    engine.pause()
                    var handled = false
                    host.postLater {
                        handler()
                        handled = true
                    }
                    var taken = 0
                    while (!handled) check(taken++ < MAX_STEPS && step()) { "the held end handler never ran ($host)" }
                    engine.setSpeed(PAUSED_SPEED)
                    engine.start()
                    engine.setSpeed(PAUSED_SPEED)
                }
                advanceBy(OBSERVE_MS)
                check(!composed.hazards.frozen && composed.hazards.effectiveRate == PAUSED_SPEED.toDouble()) {
                    "control: the resume does not play at $PAUSED_SPEED (${composed.hazards.effectiveRate}, frozen=${composed.hazards.frozen})"
                }
                // The pause of the gap, the first play after it, and the last rate the property took between the two (a write
                // while not playing: the paused speed, or the wrap's return to 1).
                val entries: List<NativeCallEntry> = native.log.entries
                val pauseAt: Int = entries.indexOfFirst { it.call == NativeCall.PAUSE && it.tMs >= wrapAtMs }
                check(pauseAt >= 0) { "control: no pause after the wrap\n${native.log.tail(30)}" }
                val playAt: Int = (pauseAt until entries.size).firstOrNull { entries[it].call == NativeCall.PLAY } ?: -1
                check(playAt >= 0) { "control: no play after the pause" }
                val writeAt: Int = (pauseAt until playAt).lastOrNull { entries[it].call == NativeCall.SET_RATE && entries[it].effective } ?: -1
                check(writeAt >= 0) { "control: no rate was written while paused\n${native.log.tail(30)}" }
                val play: NativeCallEntry = entries[playAt]
                val write: NativeCallEntry = entries[writeAt]
                check(play.tMs - write.tMs >= IDLE_GAP_MS) {
                    "the play came ${play.tMs - write.tMs} ms after the rate ${write.arg} written while paused, inside the " +
                        "$IDLE_GAP_MS ms gap (seeks: ${native.log.calls(NativeCall.SEEK).filter { it.tMs >= wrapAtMs }})\n${native.log.tail(30)}"
                }
            } finally {
                engine.release()
                advanceBy(50)
            }
        }
    }.exceptionOrNull()?.let { "[idle inGap=$inGap] ${it.message}" }

    @Test
    fun `a speed set while paused as a looping clip wraps keeps the next play out of the idle gap`() {
        assertEquals(null, idleCase(inGap = false), "control (pause, end handler, speed, play) failed")
        assertEquals(null, idleCase(inGap = true))
    }

    private companion object {
        const val NANOS_PER_MS: Double = 1_000_000.0
        const val MAX_STEPS: Int = 200_000
        const val CLIP_MS: Double = 10_000.0
        const val START_MS: Long = 9_000L
        const val SPEED: Float = 2f
        const val PAUSED_SPEED: Float = 3f
        const val IDLE_GAP_MS: Double = 200.0
        /** Set-up wait: the delayed play of the seek path (200 ms) and the speed given 300 ms after it (see FxPlayback.start). */
        const val SETTLE_MS: Long = 600L
        const val OBSERVE_MS: Long = 1_500L
    }
}
