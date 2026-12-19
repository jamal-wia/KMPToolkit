package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeStatus
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A speed held until the playhead moves must not be held forever by a player that plays on but reports its time
 * unevenly: here every third reading runs [LEAD_MS] ahead of the clock, so no 200 ms of the readings stays within what
 * the clock allows. A playhead that stands still must still get no speed.
 *
 * The readings are written by the test itself (no time part): the position and each `onCurrentTime` tick.
 */
class UnevenReadingsSpeedModelTest {

    private class Rig(val engine: JavaFxVideoEngine, val backend: ScriptedBackend) {
        val native: ScriptedNativePlayer get() = backend.last
    }

    private fun FxModelScope.withPlayingEngine(body: Rig.() -> Unit) {
        val backend = ScriptedBackend(host)
        val watched: HazardBackend = hazardBackend(backend)
        val engine = JavaFxVideoEngine(runtime = {}, backend = { watched })
        load(engine, VideoSource.Asset(TestClip.ASSET))
        try {
            Rig(engine, backend).body()
        } finally {
            engine.release()
            advanceBy(50)
        }
    }

    /** Publishes a reading every [TICK_MS] for [forMs], as [reading] says for the milliseconds since the play. */
    private fun FxModelScope.tick(rig: Rig, fromMs: Long, forMs: Long, reading: (index: Int, sinceMs: Long) -> Double) {
        var since: Long = fromMs
        var index = 0
        while (since < fromMs + forMs) {
            advanceBy(TICK_MS)
            since += TICK_MS
            rig.native.positionMs = reading(index++, since)
            checkNotNull(rig.native.events).onCurrentTime()
        }
    }

    /** `play()`, readings for a quarter of a second, then a speed of 2 while the player is playing, as a user gives it. */
    private fun FxModelScope.speedShortlyAfterPlay(rig: Rig, reading: (Int, Long) -> Double) {
        rig.engine.start()
        tick(rig, 0L, SPEED_AFTER_MS, reading)
        assertEquals(NativeStatus.PLAYING, rig.native.status, "the scripted player is not playing")
        rig.engine.setSpeed(2f)
        tick(rig, SPEED_AFTER_MS, WAIT_MS, reading)
    }

    @Test
    fun aSpeedShortlyAfterPlayIsGivenWhenEveryThirdReadingLeadsTheClock() = fxModel {
        withPlayingEngine {
            speedShortlyAfterPlay(this) { index, since -> since + if (index % 3 == 2) LEAD_MS else 0.0 }

            assertEquals(2.0, native.rate, "the speed was never given\n${native.log}")
        }
    }

    @Test
    fun aSpeedGivenAfterASeekWhilePlayingIsGivenWhenEveryThirdReadingLeadsTheClock() = fxModel {
        withPlayingEngine {
            engine.start()
            tick(this, 0L, 1_000L) { _, since -> since.toDouble() }
            engine.seekTo(0L)
            engine.setSpeed(2f)
            tick(this, 0L, WAIT_MS) { index, since -> since + if (index % 3 == 2) LEAD_MS else 0.0 }

            assertEquals(2.0, native.rate, "the speed was never given\n${native.log}")
        }
    }

    @Test
    fun aPlayheadThatJumpsToTheEndAndStandsThereIsGivenNoSpeed() = fxModel {
        withPlayingEngine {
            speedShortlyAfterPlay(this) { _, since -> if (since < 40L) since.toDouble() else TestClip.DURATION_MS.toDouble() }

            assertEquals(1.0, native.rate, "a standing playhead was given a speed\n${native.log}")
        }
    }

    @Test
    fun aSingleLaterStepForwardOfAStandingPlayheadGivesNoSpeed() = fxModel {
        withPlayingEngine {
            // The step back just before makes the first answer count afresh, so it rejects the jump as faster than the
            // clock; the jump is late enough to fall inside a window of the second answer and small enough for its clock.
            speedShortlyAfterPlay(this) { _, since ->
                when {
                    since < JUMP_AT_MS - TICK_MS -> 40.0
                    since < JUMP_AT_MS -> 39.0
                    else -> 439.0
                }
            }

            assertEquals(1.0, native.rate, "a standing playhead was given a speed\n${native.log}")
        }
    }

    @Test
    fun aLaterJumpToTheEndOfAStandingPlayheadGivesNoSpeed() = fxModel {
        withPlayingEngine {
            speedShortlyAfterPlay(this) { _, since -> if (since < JUMP_AT_MS) 40.0 else TestClip.DURATION_MS.toDouble() }

            assertEquals(1.0, native.rate, "a standing playhead was given a speed\n${native.log}")
        }
    }

    private companion object {
        const val JUMP_AT_MS: Long = 1_200L
        const val TICK_MS: Long = 50L
        const val SPEED_AFTER_MS: Long = 250L
        const val WAIT_MS: Long = 2_000L
        const val LEAD_MS: Double = 120.0
    }
}
