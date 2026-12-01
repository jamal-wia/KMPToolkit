// copy to: kmptoolkit-video-player-javafx/src/jvmTest/kotlin/io/github/jamal_wia/kmptoolkit/video/player/javafx/model/JavaFxResumeAfterSeekWhilePlayingAdvVBoss5ModelTest.kt
// run: cd <worktree> && ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-video-player-javafx:jvmTest --tests 'io.github.jamal_wia.kmptoolkit.video.player.javafx.model.JavaFxResumeAfterSeekWhilePlayingAdvVBoss5ModelTest' --rerun
package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit V boss 5: a resume at a speed other than 1 after a pause, where the only native seek was one the caller made while the
 * clip was playing, long before the pause (a scrub while playing, then playback for a second, then pause and play).
 *
 * Contract: docs/kmptoolkit-video-player-javafx/05-platform-notes.md, "Playback speed": "When a native seek is already pending
 * (the caller's own `seekTo`, or the restart after the source ended), it issues `play()` and gives the speed right after it" and
 * "When no seek is pending and the playhead is further on ... a resume at a speed other than 1 ... plays from exactly where it
 * was paused with no native seek, and the speed is given as one away-and-back once the playhead has moved about 200 ms at
 * normal speed". The reason given there for the first rule is the order seek, then `play()`, then the rate change "before the
 * native player reports playing"; a seek the decoder has already played through for a second is no seek pending at the resume,
 * and a rate change right after a plain `play()` "can freeze the playhead for good (about one resume in four)".
 *
 * Oracle: the native call log (when the away-and-back reaches the native player relative to the resume's `play()`), the same
 * oracle as `ResumeFamilyModelTest.aResumeAtASpeedOfFourGivesTheSpeedOnceTheDecoderRanForAMoment`, which is the control here
 * (the same calls without the seek while playing).
 */
class JavaFxResumeAfterSeekWhilePlayingAdvVBoss5ModelTest {

    /** Returns the time of every effective rate write after the resume's play, relative to that play, and the play's time. */
    private fun resumeCase(seekWhilePlaying: Boolean, speed: Float): Pair<List<Pair<Double, Double>>, String> {
        var result: Pair<List<Pair<Double, Double>>, String>? = null
        fxModel {
            val backend: ComposedBackend = composeAll(ScriptedBackend(host, clip = ClipModel(durationMs = CLIP_MS)))
            val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
            load(engine, VideoSource.Asset(TestClip.ASSET))
            try {
                val composed: ComposedPlayer = backend.last
                val native: ScriptedNativePlayer = composed.player
                engine.setSpeed(speed)
                engine.start()
                advanceBy(PLAY_BEFORE_SEEK_MS)
                if (seekWhilePlaying) engine.seekTo(SEEK_TARGET_MS)
                // The clip plays on well past every window of that seek (300 ms) and the speed is in force before the pause.
                advanceBy(PLAY_AFTER_SEEK_MS)
                check(!composed.hazards.frozen && composed.hazards.effectiveRate == speed.toDouble()) {
                    "control: the clip does not play at $speed before the pause (${composed.hazards.effectiveRate})\n${native.log.tail()}"
                }
                engine.pause()
                advanceBy(PAUSE_MS)
                // VideoPlayer.play() from Paused: engine start(), then setSpeed(speed) (EngineVideoPlayer.playLocked).
                engine.start()
                engine.setSpeed(speed)
                advanceBy(OBSERVE_MS)
                val playAt: Double = native.log.calls(NativeCall.PLAY).last().tMs
                val rates: List<Pair<Double, Double>> = native.log.calls(NativeCall.SET_RATE)
                    .filter { it.effective && it.tMs >= playAt }
                    .map { (it.tMs - playAt) to (it.arg ?: Double.NaN) }
                check(composed.hazards.effectiveRate == speed.toDouble()) { "control: the speed never arrived\n${native.log.tail(30)}" }
                result = rates to native.log.tail(30).toString()
            } finally {
                engine.release()
                advanceBy(50)
            }
        }
        return checkNotNull(result)
    }

    @Test
    fun `a resume after a pause whose only seek was made while playing gives the speed once the playhead has moved`() {
        for (speed: Float in listOf(2f, 4f)) {
            val (control: List<Pair<Double, Double>>, controlLog: String) = resumeCase(seekWhilePlaying = false, speed = speed)
            assertTrue(control.isNotEmpty() && control.all { it.first >= SETTLE_MS }, "control at $speed: $control\n$controlLog")
            val (rates: List<Pair<Double, Double>>, log: String) = resumeCase(seekWhilePlaying = true, speed = speed)
            assertEquals(listOf(1.0, speed.toDouble()), rates.map { it.second }, "one away-and-back at $speed\n$log")
            val early: List<Pair<Double, Double>> = rates.filter { it.first < SETTLE_MS }
            assertTrue(
                early.isEmpty(),
                "at a speed of $speed the resume (pause, play) after a seek made ${PLAY_AFTER_SEEK_MS} ms of playback before the pause " +
                    "wrote the rate ${early.map { it.second }} ${early.map { it.first }} ms after its plain play(), inside the about " +
                    "100 ms after a plain play() where a rate change can freeze the macOS playhead; the same calls without that seek " +
                    "give it ${control.map { it.first }} ms after the play\n$log",
            )
        }
    }

    private companion object {
        const val CLIP_MS: Double = 20_000.0
        const val PLAY_BEFORE_SEEK_MS: Long = 400L
        const val SEEK_TARGET_MS: Long = 600L
        const val PLAY_AFTER_SEEK_MS: Long = 1_000L
        const val PAUSE_MS: Long = 300L
        const val OBSERVE_MS: Long = 1_000L

        /** The settle of a resume with no seek pending: 200 ms of movement on 100 ms ticks, 300 ms after the play. */
        const val SETTLE_MS: Double = 200.0
    }
}
