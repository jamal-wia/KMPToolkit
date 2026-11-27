package io.github.jamal_wia.kmptoolkit.audio.player.testing

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.RepeatMode
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Unit P, round 1, character `catalogue`: the fake against the engine contract it models (PLAN 3.3) and the player's
 * numeric edge rules driven through it. Seeded randomness only; the seed is in every failure message.
 */
class FakePlaybackEngineCatalogueAdvP1Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private fun TestScope.newPlayer(engine: FakePlaybackEngine, config: AudioPlayerConfig = AudioPlayerConfig()): AudioPlayer =
        createAudioPlayer(engine, config, StandardTestDispatcher(testScheduler))

    /**
     * `FakePlaybackEngine.advancePositionBy` KDoc: "Moves the playhead forward by amountMs, never past durationMs while that is
     * known. The sum saturates both ways, so an amount as large as Long.MAX_VALUE lands on the end instead of wrapping around,
     * and a negative amount floors at 0. While durationMs is 0 (unknown) the playhead is not clamped to it".
     * `advancePositionTo` KDoc: "A negative position is floored at 0". Checked against an exact model on extreme values.
     */
    @Test
    fun `advance arithmetic saturates exactly and never wraps`() {
        val seed = 20_261_127L
        val random = Random(seed)
        val edges: List<Long> = listOf(0L, 1L, -1L, 9_999L, 10_000L, 10_001L, Long.MAX_VALUE, Long.MAX_VALUE - 1, Long.MIN_VALUE, Long.MIN_VALUE + 1)
        fun pick(): Long = if (random.nextInt(3) == 0) random.nextLong() else edges[random.nextInt(edges.size)]
        // Saturating exact model, no wrapping: compare through the sign structure of the operands.
        fun satAdd(a: Long, b: Long): Long {
            val sum: Long = a + b
            return if (((a xor sum) and (b xor sum)) < 0L) (if (a < 0L) Long.MIN_VALUE else Long.MAX_VALUE) else sum
        }
        repeat(2_000) { round: Int ->
            val duration: Long = if (random.nextBoolean()) 0L else 10_000L
            val engine = FakePlaybackEngine(durationMs = duration)
            val start: Long = pick()
            engine.advancePositionTo(start)
            val base: Long = engine.positionMs
            assertEquals(maxOf(0L, start), base, "seed=$seed round=$round: advancePositionTo($start)")
            val amount: Long = pick()
            engine.advancePositionBy(amount)
            val expectedSum: Long = maxOf(0L, satAdd(base, amount))
            val expected: Long = if (duration > 0L) minOf(expectedSum, duration) else expectedSum
            assertEquals(expected, engine.positionMs, "seed=$seed round=$round: duration=$duration start=$start amount=$amount")
            assertTrue(engine.positionMs >= 0L, "seed=$seed round=$round: negative playhead")
        }
    }

    /**
     * `FakePlaybackEngine` KDoc example (verbatim shape): a 30 s fake, prepare, play, advance to the end, complete: the player
     * ends `Completed(30_000)`. A docs-as-test of the class comment.
     */
    @Test
    fun `the class comment example runs as written`() = runTest {
        val engine = FakePlaybackEngine(durationMs = 30_000)
        val player: AudioPlayer = createAudioPlayer(engine, coroutineContext = StandardTestDispatcher(testScheduler))
        try {
            player.prepare(AudioSource.Remote("https://example.test/track.mp3"))
            player.play()
            engine.advancePositionTo(30_000)
            engine.completePlayback()

            assertEquals(PlayerState.Completed(30_000), player.stateFlow.value)
        } finally {
            player.release()
        }
    }

    /**
     * Engine contract, "[setVolume] and [setLooping] apply to the loaded source and to every later one until changed" and
     * `AudioPlayer.setVolume` KDoc ("NaN is ignored, -0f becomes 0f"): what a consumer's test reads back from the fake after
     * hostile numbers. The fake sees only effective, clamped, positive-zero values.
     */
    @Test
    fun `the fake only ever sees clamped finite volumes and positive zero`() = runTest {
        val engine = FakePlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(source)
            val inputs: List<Float> = listOf(
                Float.NaN, -0f, 0f, 0.5f, 1.5f, -3f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.MIN_VALUE, -Float.MIN_VALUE,
            )
            for (input: Float in inputs) {
                player.setVolume(input)
                val seen: Float = engine.appliedVolume
                assertTrue(!seen.isNaN() && seen in 0f..1f, "input $input reached the fake as $seen")
                assertTrue(seen != 0f || seen.toRawBits() == 0, "input $input reached the fake as a negative zero")
                assertEquals(player.volumeFlow.value, seen, "input $input: flow and engine agree")
            }
            player.setMuted(true)
            for (input: Float in inputs) {
                player.setVolume(input)
                assertEquals(0, engine.appliedVolume.toRawBits(), "muted: input $input must reach the fake as +0f")
            }
        } finally {
            player.release()
        }
    }

    /**
     * `FakePlaybackEngine(supportedSpeedRange)` KDoc: "a test of a speed menu gives the fake the range of the engine it stands
     * for", plus the invalid-range rule through the fake: `createAudioPlayer` throws `IllegalArgumentException` before the fake
     * is wired (`hasListener` stays false) and the speed the fake sees on `play` is inside the range.
     */
    @Test
    fun `a fake with an invalid range is rejected unwired and a valid one bounds what the fake sees`() = runTest {
        for (range: ClosedFloatingPointRange<Float> in listOf(Float.NaN..1f, -1f..2f, 2f..1f, 0f..0f, Float.POSITIVE_INFINITY..Float.POSITIVE_INFINITY)) {
            val engine = FakePlaybackEngine(supportedSpeedRange = range)
            assertFailsWith<IllegalArgumentException>("range $range") { createAudioPlayer(engine) }
            assertFalse(engine.hasListener, "range $range: the fake was wired before the range was rejected")
        }
        val engine = FakePlaybackEngine(supportedSpeedRange = 0.5f..1.5f)
        val player: AudioPlayer = newPlayer(engine)
        try {
            assertEquals(0.5f..1.5f, player.playbackSpeedRange)
            player.prepare(source)
            assertEquals(1f, engine.appliedSpeed)
            player.setPlaybackSpeed(Float.POSITIVE_INFINITY)
            player.play()
            assertEquals(1.5f, engine.appliedSpeed)
            player.setPlaybackSpeed(0.1f)
            assertEquals(0.5f, engine.appliedSpeed)
            player.setPlaybackSpeed(Float.NaN)
            assertEquals(0.5f, player.playbackSpeedFlow.value)
        } finally {
            player.release()
        }
    }

    /**
     * `FakePlaybackEngine.releaseCount`/`disposeCount` KDoc: "1 after any number of release() calls" (dispose) and "Every loaded
     * source the player replaces or unloads adds one more" (release). A replaced and an unloaded source each add exactly one;
     * `release()` thrice adds the one and disposes once; the listener is detached.
     */
    @Test
    fun `release and dispose counts follow the documented arithmetic`() = runTest {
        val engine = FakePlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source) // the first source: nothing to free before it
        assertEquals(0, engine.releaseCount)
        player.prepare(AudioSource.File("/tmp/b.mp3")) // replaces one
        assertEquals(1, engine.releaseCount)
        player.unload() // unloads one
        assertEquals(2, engine.releaseCount)
        player.release()
        player.release()
        player.close()
        assertEquals(3, engine.releaseCount, "the final release frees once more")
        assertEquals(1, engine.disposeCount)
        assertFalse(engine.hasListener)
        assertEquals(2, engine.loadedSources.size)
    }

    /**
     * `FakePlaybackEngine.completePlayback` KDoc: "While isLooping is true it rewinds the playhead to 0 and reports nothing",
     * and `RepeatMode.One` "the state never becomes Completed": the fake and the player agree across mode flips at the end,
     * the fake never reports while looping, and a fake completion under Off reaches Completed at its duration.
     */
    @Test
    fun `completePlayback follows the repeat mode the player pushed`() = runTest {
        val engine = FakePlaybackEngine(durationMs = 5_000L)
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.setRepeatMode(RepeatMode.One)
            player.prepare(source)
            player.play()
            engine.advancePositionTo(5_000L)
            engine.completePlayback()
            assertEquals(0L, engine.positionMs, "a looping fake restarts at its end")
            assertTrue(player.stateFlow.value is PlayerState.Playing, "no completion was reported under One: ${player.stateFlow.value}")
            player.setRepeatMode(RepeatMode.Off)
            engine.advancePositionTo(5_000L)
            engine.completePlayback()
            assertEquals(PlayerState.Completed(5_000L), player.stateFlow.value)
            player.setRepeatMode(RepeatMode.One)
            assertEquals(PlayerState.Completed(5_000L), player.stateFlow.value, "a flip after the end does not unwind it")
            player.play()
            assertTrue(player.stateFlow.value is PlayerState.Playing)
            assertEquals(0L, engine.positionMs)
        } finally {
            player.release()
        }
    }
}
