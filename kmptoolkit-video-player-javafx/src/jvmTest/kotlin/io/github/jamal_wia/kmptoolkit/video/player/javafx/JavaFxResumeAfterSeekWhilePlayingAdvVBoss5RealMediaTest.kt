// copy to: kmptoolkit-video-player-javafx/src/jvmTest/kotlin/io/github/jamal_wia/kmptoolkit/video/player/javafx/JavaFxResumeAfterSeekWhilePlayingAdvVBoss5RealMediaTest.kt (and add "JavaFxResumeAfterSeekWhilePlayingAdvVBoss5RealMediaTest" to realMediaSoakClasses in kmptoolkit-video-player-javafx/build.gradle.kts)
// run: cd <worktree> && ANDROID_HOME=$HOME/Library/Android/sdk timeout 600 ./gradlew --console=plain :kmptoolkit-video-player-javafx:jvmRealMediaTest --tests 'io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxResumeAfterSeekWhilePlayingAdvVBoss5RealMediaTest' -Pjavafx.required=true
package io.github.jamal_wia.kmptoolkit.video.player.javafx

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Unit V boss 5, real-media twin of `model.JavaFxResumeAfterSeekWhilePlayingAdvVBoss5ModelTest`: on the real macOS decoder, a
 * clip at twice the speed that was seeked while playing, played on for a moment, paused and played again (engine `start()` then
 * `setSpeed(2)`, as `VideoPlayer.play()` makes them) must not stand still with the status PLAYING more often than the same calls
 * without the seek while playing.
 *
 * Contract: docs/kmptoolkit-video-player-javafx/05-platform-notes.md, "Playback speed": a resume with no seek pending "plays from
 * exactly where it was paused with no native seek, and the speed is given as one away-and-back once the playhead has moved about
 * 200 ms"; "A rate change right after a plain `play()` can freeze the playhead for good (about one resume in four in the
 * measurements)".
 *
 * TIER R (real-media soak, `jvmRealMediaTest`, `-Pjavafx.required=true`, nothing else JavaFX running). Knobs
 * `-Pkmptoolkit.test.boss5.trials=<n>` (40 per arm) and `-Pkmptoolkit.test.boss5.maxHeld=<n>` (1, the bound the B6 pin uses).
 *
 * One trial: from paused, `seekTo(200)` and `start()` (the setup; a setup that does not move is counted apart and recovered),
 * then in the suspect arm `seekTo(600)` while playing, in the control arm nothing; the clip plays on until the published time
 * has passed 1100 ms and at least 400 ms of real time since that point; `pause()`, a rest of 300 ms, `start()`, `setSpeed(2)`.
 * The trial is HELD when the playhead does not advance by 400 ms from the lowest position seen since the resume within 5 s; a
 * held trial is recovered (a seek to where it stands) so that it cannot carry into the next one. The arms alternate.
 */
@OptIn(ToolkitInternalApi::class)
class JavaFxResumeAfterSeekWhilePlayingAdvVBoss5RealMediaTest {

    private var engine: JavaFxVideoEngine? = null

    @BeforeTest
    fun setUp() {
        assumeJavaFxMedia()
    }

    @AfterTest
    fun tearDown() {
        engine?.release()
    }

    private fun knob(name: String, default: Int): Int =
        System.getProperty("kmptoolkit.test.boss5.$name")?.toIntOrNull() ?: default

    /** Waits until the playhead has advanced [ADVANCE_MS] from the lowest position seen, within [HOLD_WINDOW_MS]. */
    private fun moves(engine: JavaFxVideoEngine): Boolean {
        var lowest: Long = engine.positionMs()
        return try {
            awaitTrue(HOLD_WINDOW_MS, { "held" }) {
                val position: Long = engine.positionMs()
                if (position < lowest) lowest = position
                position - lowest >= ADVANCE_MS
            }
            true
        } catch (_: AssertionError) {
            false
        }
    }

    private fun recover(engine: JavaFxVideoEngine) {
        engine.seekTo(engine.positionMs())
        moves(engine)
    }

    @Test
    fun `a resume at twice the speed after a seek made while playing holds no more often than the same resume without it`() {
        val trials: Int = knob("trials", DEFAULT_TRIALS)
        val maxHeld: Int = knob("maxHeld", DEFAULT_MAX_HELD)
        val engine = JavaFxVideoEngine(readyTimeoutMs = 15_000L).also { this.engine = it }
        runBlocking { withTimeout(20_000L) { engine.load(VideoSource.Asset(TestClip.ASSET)) } }
        engine.setSpeed(SPEED)
        val heldSuspect: MutableList<Int> = mutableListOf()
        val heldControl: MutableList<Int> = mutableListOf()
        var setupHeld = 0
        for (trial: Int in 0 until 2 * trials) {
            val suspect: Boolean = trial % 2 == 0
            engine.seekTo(SETUP_SEEK_MS)
            engine.start()
            var setupMoved = true
            try {
                awaitTrue(HANG_MS, { "setup" }) { engine.positionMs() >= SETUP_REACHED_MS }
            } catch (_: AssertionError) {
                setupMoved = false
            }
            if (!setupMoved) {
                setupHeld++
                recover(engine)
                engine.pause()
                continue
            }
            if (suspect) engine.seekTo(SCRUB_TARGET_MS)
            // timing-hygiene-ignore: TH2 producer the stamp is taken where the scrub call is made
            val scrubbedAt: Long = System.nanoTime()
            awaitTrue(HANG_MS, { "the playhead never passed $PAUSE_AT_MS ms (trial $trial, suspect=$suspect)" }) {
                // timing-hygiene-ignore: TH2 bound the real decoder plays on for a real length, the wait itself has the hang bound
                engine.positionMs() >= PAUSE_AT_MS && System.nanoTime() - scrubbedAt >= PLAY_ON_NANOS
            }
            engine.pause()
            // timing-hygiene-ignore: TH1 inject the user's rest between pause() and play() is the premise of the trial; nothing waits on it
            Thread.sleep(REST_MS)
            engine.start()
            engine.setSpeed(SPEED)
            if (!moves(engine)) {
                (if (suspect) heldSuspect else heldControl) += trial
                recover(engine)
            }
            engine.pause()
        }
        println(
            "BOSS5-RESUME-AFTER-SEEK held suspect=${heldSuspect.size} of $trials $heldSuspect, control=${heldControl.size} of $trials " +
                "$heldControl, setup held=$setupHeld",
        )
        assertTrue(
            heldSuspect.size <= maxHeld,
            "after a seek made while playing, pause() and play() at twice the speed left the playhead standing still for " +
                "${HOLD_WINDOW_MS / 1_000L} s in ${heldSuspect.size} of $trials trials (allowed at most $maxHeld; the same resume " +
                "without that seek held ${heldControl.size} of $trials; setup held $setupHeld)",
        )
    }

    private companion object {
        const val DEFAULT_TRIALS: Int = 40
        const val DEFAULT_MAX_HELD: Int = 1
        const val SPEED: Float = 2f
        const val SETUP_SEEK_MS: Long = 200L
        const val SETUP_REACHED_MS: Long = 500L
        const val SCRUB_TARGET_MS: Long = 600L
        const val PAUSE_AT_MS: Long = 1_100L
        const val PLAY_ON_NANOS: Long = 400_000_000L
        const val REST_MS: Long = 300L
        const val HANG_MS: Long = 8_000L
        const val HOLD_WINDOW_MS: Long = 5_000L
        const val ADVANCE_MS: Long = 400L
    }
}
