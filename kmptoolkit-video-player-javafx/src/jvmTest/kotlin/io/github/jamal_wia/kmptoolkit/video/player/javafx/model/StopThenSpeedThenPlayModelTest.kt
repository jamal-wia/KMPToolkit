package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The calls the shared player makes for `stop()`, a speed and `play()` in a row (seed 1004 of the FX-thread sequence fuzz left the macOS
 * playhead at 0 for good after `stop, speed 3, play, speed 3`): `pause()`, `seekTo(0)`, `setSpeed(3)`, `start()`, `setSpeed(3)`. Every
 * spacing of the calls the fuzz uses is tried, on a player that was playing, with the hazard part reading a seek 100 ms old as settled
 * (the measured reading, see [SeekThenPlainPlayRateModelTest]). Virtual time.
 */
class StopThenSpeedThenPlayModelTest {

    private fun FxModelScope.run(wasPlaying: Boolean, gap1: Long, gap2: Long, gap3: Long, sameSpeedAgain: Boolean): String? {
        val backend: ComposedBackend = composeAll(
            ScriptedBackend(host, clip = ClipModel(durationMs = 60_000.0), script = StatusScript()),
            timeScript = TimeScript(),
            hazardConfig = HazardConfig(settledSeekMs = 100.0),
        )
        val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
        load(engine, VideoSource.Asset(TestClip.ASSET))
        try {
            if (wasPlaying) {
                engine.start()
                advanceBy(1_000)
                engine.seekTo(110L)
            }
            engine.pause()
            engine.seekTo(0L)
            advanceBy(gap1)
            engine.setSpeed(3f)
            advanceBy(gap2)
            engine.start()
            advanceBy(gap3)
            if (sameSpeedAgain) engine.setSpeed(3f)
            advanceBy(3_000)
            val composed: ComposedPlayer = backend.last
            val violation: String? = runCatching { composed.monitor.assertNoViolation() }.exceptionOrNull()?.message
            if (violation != null) return "violation: ${violation.take(200)}"
            if (composed.hazards.frozen) return "frozen"
            if (composed.hazards.effectiveRate != 3.0) return "rate ${composed.hazards.effectiveRate}"
            return null
        } finally {
            engine.release()
            advanceBy(50)
        }
    }

    @Test
    fun stopSpeedPlayIsNeverFrozenWhateverTheSpacing() = fxModel {
        val gaps: List<Long> = listOf(0L, 5L, 80L, 150L, 400L, 900L)
        val failures: MutableList<String> = mutableListOf()
        for (wasPlaying in listOf(true, false)) for (g1 in gaps) for (g2 in gaps) for (g3 in gaps) for (again in listOf(true, false)) {
            val r: String? = run(wasPlaying, g1, g2, g3, again)
            if (r != null) failures += "playing=$wasPlaying gaps=$g1/$g2/$g3 again=$again: $r"
        }
        assertEquals(emptyList(), failures.take(20), "${failures.size} failing spacings")
    }

    /**
     * The whole tail of the logged fuzz sequence (`speed(1.0) seekForward seekTo(110) stop speed(3.0) play speed(3.0)`) after a random
     * history, with the fuzz's own spacings between calls, from fixed seeds.
     */
    @Test
    fun theWholeFuzzTailAfterARandomHistoryIsNeverFrozen() = fxModel {
        val gaps: List<Long> = listOf(0L, 0L, 0L, 1L, 5L, 20L, 80L, 150L, 400L, 900L)
        val failures: MutableList<String> = mutableListOf()
        for (seed in 1..SEQUENCES) {
            val rnd = kotlin.random.Random(seed)
            val log: MutableList<String> = mutableListOf()
            val backend: ComposedBackend = composeAll(
                ScriptedBackend(host, clip = ClipModel(durationMs = 3_000.0), script = StatusScript()),
                timeScript = TimeScript(),
                hazardConfig = HazardConfig(settledSeekMs = 100.0),
            )
            val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
            load(engine, VideoSource.Asset(TestClip.ASSET))
            try {
                fun gap() {
                    val g: Long = gaps[rnd.nextInt(gaps.size)]
                    log += "+${g}ms"
                    advanceBy(g)
                }
                repeat(rnd.nextInt(0, 5)) {
                    when (rnd.nextInt(6)) {
                        0, 5 -> { log += "start"; engine.start() }
                        1 -> { log += "pause"; engine.pause() }
                        2 -> { val t: Long = rnd.nextLong(0L, 3_100L); log += "seek($t)"; engine.seekTo(t) }
                        3 -> { val v: Float = listOf(0.5f, 1f, 1.5f, 2f, 3f)[rnd.nextInt(5)]; log += "speed($v)"; engine.setSpeed(v) }
                        else -> { log += "stop"; engine.pause(); engine.seekTo(0L) }
                    }
                    gap()
                }
                log += "| tail"
                engine.setSpeed(1f); gap()
                engine.seekTo((engine.positionMs() + rnd.nextLong(100L, 2_000L)).coerceAtMost(3_000L)); gap()
                engine.seekTo(110L); gap()
                engine.pause(); engine.seekTo(0L); gap()
                engine.setSpeed(3f); gap()
                engine.start(); gap()
                engine.setSpeed(3f)
                advanceBy(4_000)
                val composed: ComposedPlayer = backend.last
                val violation: String? = runCatching { composed.monitor.assertNoViolation() }.exceptionOrNull()?.message
                val verdict: String? = when {
                    violation != null -> "violation: ${violation.take(160)}"
                    composed.hazards.frozen -> "frozen"
                    else -> null
                }
                if (verdict != null) failures += "seed $seed after $log: $verdict\n${composed.player.log.entries.filter { it.call != NativeCall.SNAPSHOT }.takeLast(40).joinToString("\n")}"
            } finally {
                engine.release()
                advanceBy(50)
            }
        }
        assertEquals(emptyList(), failures.take(15), "${failures.size} of $SEQUENCES sequences failed")
    }

    private companion object {
        const val SEQUENCES: Int = 6000
    }
}
