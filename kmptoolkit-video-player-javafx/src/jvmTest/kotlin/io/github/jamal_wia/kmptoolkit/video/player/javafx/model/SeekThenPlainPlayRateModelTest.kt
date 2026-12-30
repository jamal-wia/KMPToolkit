package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A play() that follows a seek which has settled is a plain play, and a rate change right after it froze the macOS playhead at the
 * seek target (measured with a bare `MediaPlayer`: a rate change 7 ms after a play that came 100 ms or more after its seek froze it in
 * 3 to 9 of 16 runs, and 12 of 25 through the engine for `setSpeed(2); seekTo(0); start()`; a rate change 250 ms or more after such a
 * play never did, 0 of 32). The engine gives the speed [SETTLE_MS] after such a play, on a timer, and never inside the freeze window.
 *
 * The hazard part runs with [HazardConfig.settledSeekMs] = [SETTLED_SEEK_MS], the measured reading: a seek that old at the play is no
 * seek in flight. Virtual time.
 */
class SeekThenPlainPlayRateModelTest {

    private class Rig(val engine: JavaFxVideoEngine, val backend: ComposedBackend) {
        val composed: ComposedPlayer get() = backend.last
        val native: ScriptedNativePlayer get() = composed.player
    }

    private fun FxModelScope.rig(body: Rig.() -> Unit) {
        val backend: ComposedBackend = composeAll(
            ScriptedBackend(host, clip = ClipModel(durationMs = 60_000.0), script = StatusScript()),
            timeScript = TimeScript(),
            hazardConfig = HazardConfig(settledSeekMs = SETTLED_SEEK_MS),
        )
        val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
        load(engine, VideoSource.Asset(TestClip.ASSET))
        try {
            Rig(engine, backend).body()
        } finally {
            engine.release()
            advanceBy(50)
        }
    }

    private fun Rig.assertSpeedGivenOutsideTheFreezeWindow(speed: Double) {
        composed.monitor.assertNoViolation()
        assertTrue(!composed.hazards.frozen, "the decoder froze\n${native.log.tail(30)}")
        assertEquals(speed, composed.hazards.effectiveRate, "the decoder runs at the speed\n${native.log.tail(30)}")
        val play: NativeCallEntry = native.log.calls(NativeCall.PLAY).last()
        val writes: List<NativeCallEntry> = native.log.calls(NativeCall.SET_RATE).filter { it.effective && it.arg == speed && it.tMs >= play.tMs }
        assertTrue(writes.isNotEmpty(), "the speed was never given after the play\n${native.log.tail(30)}")
        assertTrue(
            writes.first().tMs - play.tMs >= FREEZE_FREE_MS,
            "the speed was given ${writes.first().tMs - play.tMs} ms after the play, inside its freeze window\n${native.log.tail(30)}",
        )
    }

    @Test
    fun aSpeedSetBeforeASeekAndAStartIsGivenAfterThePlayHasLeftItsFreezeWindow() = fxModel {
        rig {
            engine.setSpeed(2f)
            engine.seekTo(0L)
            engine.start()
            advanceBy(1_500)
            assertSpeedGivenOutsideTheFreezeWindow(2.0)
        }
    }

    @Test
    fun aSpeedGivenRightAfterTheStartOfAPlayerSeekedLongBeforeIsGivenAfterTheFreezeWindowToo() = fxModel {
        rig {
            engine.seekTo(2_000L)
            advanceBy(1_000)
            // What the shared player does for play() at a speed: start(), then setSpeed(speed).
            engine.start()
            engine.setSpeed(2f)
            advanceBy(1_500)
            assertSpeedGivenOutsideTheFreezeWindow(2.0)
        }
    }

    @Test
    fun aSeekMadeWhileTheSpeedWaitsForItsTimerMovesTheSpeedBehindThatSeek() = fxModel {
        rig {
            engine.setSpeed(2f)
            engine.seekTo(0L)
            engine.start()
            advanceBy(250)
            engine.seekTo(500L)
            advanceBy(2_000)
            composed.monitor.assertNoViolation()
            assertEquals(2.0, composed.hazards.effectiveRate, "the speed arrived after the seek\n${native.log.tail(30)}")
        }
    }

    private companion object {
        const val SETTLED_SEEK_MS: Double = 100.0

        /** The timer of the engine after the play; the measured freeze window ended before 250 ms. */
        const val SETTLE_MS: Double = 300.0
        const val FREEZE_FREE_MS: Double = 200.0
    }
}
