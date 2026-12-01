package io.github.jamal_wia.kmptoolkit.audio.player.testing

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 5 (contract lawyer): the release counts the docs and the 7.0.0 CHANGELOG state, one scenario each, and the
 * saturation rules of `FakePlaybackEngine.advancePositionBy` against an independent oracle.
 *
 * CHANGELOG 7.0.0: "a `prepare` after an earlier one (loaded, completed or failed) now frees the engine's source first
 * through `PlaybackEngine.release()`, unless an `unload`, a cancellation or a timeout already freed it ... a consumer test
 * that does `prepare(a); prepare(b); release()` and asserts `FakePlaybackEngine.releaseCount == 1` now sees `2`."
 * docs 06-testing: "`prepare; release()` and `prepare; unload()` stay at `1`"; "`releaseCount` also counts the release of a
 * source that a later `prepare` or an `unload` replaced"; 04-api-reference: a blank path "The engine's `release()` still runs".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FakePlaybackEngineReleaseCountAdvP5Test {

    private val a: AudioSource = AudioSource.File("/a.mp3")
    private val b: AudioSource = AudioSource.File("/b.mp3")

    private fun scenario(name: String, expected: Int, body: suspend TestScope.(AudioPlayer, FakePlaybackEngine) -> Unit) = runTest {
        val engine = FakePlaybackEngine()
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        try {
            body(player, engine)
        } finally {
            player.release()
        }
        assertEquals(expected, engine.releaseCount, "release count of '$name'")
        assertEquals(1, engine.disposeCount, "dispose count of '$name'")
    }

    @Test
    fun `prepare then release frees once`() = scenario("prepare; release", 1) { player, _ -> player.prepare(a) }

    @Test
    fun `prepare then unload then release frees once for the unload and once for the release`() =
        scenario("prepare; unload; release", 2) { player, engine ->
            player.prepare(a)
            player.unload()
            assertEquals(1, engine.releaseCount, "docs: prepare; unload stays at 1")
        }

    @Test
    fun `a prepare over a loaded source frees it first`() = scenario("prepare(a); prepare(b); release", 2) { player, engine ->
        player.prepare(a)
        player.prepare(b)
        assertEquals(1, engine.releaseCount, "the replaced source was freed before b loaded")
    }

    @Test
    fun `a prepare over a completed source frees it first`() = scenario("prepare; complete; prepare; release", 2) { player, engine ->
        player.prepare(a)
        player.play()
        engine.completePlayback()
        player.prepare(b)
        assertEquals(1, engine.releaseCount)
    }

    @Test
    fun `a prepare over a failed load frees it first`() = scenario("failed prepare; prepare; release", 2) { player, engine ->
        engine.loadFailure = IllegalStateException("offline")
        player.prepare(a)
        assertEquals(0, engine.releaseCount, "control: a plain load failure frees nothing by itself")
        engine.loadFailure = null
        player.prepare(b)
        assertEquals(1, engine.releaseCount)
    }

    @Test
    fun `a prepare over a source that failed after loading frees it first`() = scenario("prepare; failPlayback; prepare; release", 2) { player, engine ->
        player.prepare(a)
        engine.failPlayback(IllegalStateException("route lost"))
        player.prepare(b)
        assertEquals(1, engine.releaseCount)
    }

    @Test
    fun `a prepare after an unload frees nothing again`() = scenario("prepare; unload; prepare; release", 2) { player, engine ->
        player.prepare(a)
        player.unload()
        player.prepare(b)
        assertEquals(1, engine.releaseCount, "the unload already freed the source")
    }

    @Test
    fun `a prepare after a cancelled load frees nothing again`() = scenario("cancelled prepare; prepare; release", 2) { player, engine ->
        engine.loadDelayMs = 500L
        val loading = launch { player.prepare(a) }
        runCurrent()
        loading.cancel()
        runCurrent()
        assertEquals(1, engine.releaseCount, "docs: the half-loaded engine was freed")
        engine.loadDelayMs = 0L
        player.prepare(b)
        assertEquals(1, engine.releaseCount, "the cancellation already freed it")
    }

    @Test
    fun `a prepare after a timed out load frees nothing again`() = scenario("timed out prepare; prepare; release", 2) { player, engine ->
        engine.loadDelayMs = 60_000L
        val loading = launch { player.prepare(a) }
        runCurrent()
        advanceTimeBy(AudioPlayerConfig.DEFAULT_LOAD_TIMEOUT.inWholeMilliseconds + 1L)
        runCurrent()
        assertTrue(loading.isCompleted, "control: the deadline ended the call")
        assertEquals(1, engine.releaseCount, "the timeout freed the engine")
        engine.loadDelayMs = 0L
        player.prepare(b)
        assertEquals(1, engine.releaseCount, "the timeout already freed it")
    }

    @Test
    fun `a blank path frees through the engine release and the next prepare frees nothing again`() =
        scenario("blank prepare; prepare; release", 2) { player, engine ->
            player.prepare(AudioSource.File("  "))
            assertEquals(1, engine.releaseCount, "docs: the engine's release() still runs")
            assertEquals(emptyList<AudioSource>(), engine.loadedSources, "control: the blank path never reached load")
            player.prepare(b)
            assertEquals(1, engine.releaseCount)
        }

    @Test
    fun `releasing twice frees once`() = scenario("prepare; release; release", 1) { player, _ ->
        player.prepare(a)
        player.release()
        player.release()
    }

    /**
     * FakePlaybackEngine.advancePositionBy: "Moves the playhead forward by [amountMs], never past [durationMs] while that is
     * known. The sum saturates both ways ... a negative amount floors at `0`. While [durationMs] is `0` (unknown) the playhead
     * is not clamped to it and simply moves." Checked against an oracle that cannot overflow.
     */
    @Test
    fun `advancePositionBy follows its documented saturation rules`() {
        val seed = 20_261_127L
        val random = Random(seed)
        val extremes: List<Long> = listOf(0L, 1L, 9_999L, 10_000L, 10_001L, Long.MAX_VALUE, Long.MAX_VALUE - 1L, Long.MIN_VALUE, Long.MIN_VALUE + 1L, -1L)
        var checked = 0
        repeat(4_000) {
            val duration: Long = if (random.nextInt(3) == 0) 0L else extremes[random.nextInt(extremes.size)].coerceAtLeast(0L)
            val engine = FakePlaybackEngine(durationMs = duration)
            val start: Long = if (random.nextBoolean()) extremes[random.nextInt(extremes.size)] else random.nextLong(0L, 20_000L)
            engine.advancePositionTo(start)
            val before: Long = engine.positionMs
            val amount: Long = if (random.nextBoolean()) extremes[random.nextInt(extremes.size)] else random.nextLong(-20_000L, 20_000L)
            engine.advancePositionBy(amount)
            // Oracle: before is never negative, so only a positive amount can overflow upwards.
            val sum: Long = if (amount > 0L && before > Long.MAX_VALUE - amount) Long.MAX_VALUE else before + amount
            val floored: Long = maxOf(sum, 0L)
            val expected: Long = if (duration > 0L) minOf(floored, duration) else floored
            assertEquals(expected, engine.positionMs, "seed $seed: duration $duration, from $before by $amount")
            checked++
        }
        assertEquals(4_000, checked, "control: every case ran")
    }
}
