package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Adversarial round 6, unit B, character translation-equivalence: the bridge is a pure translation, so it must not
 * add state of its own to the calls it forwards.
 *
 * Sentences checked (bridge docs/01-overview.md): "everything else: Forwarded to the video engine unchanged" (equal
 * values, `-0f` and `NaN` are not de-duplicated, normalised or dropped); `dispose`: "Forwarded to the video engine
 * exactly once" (a dispose that threw is still the one, as the compare-and-set of the old flag was).
 */
class BridgeForwardingEquivalenceAdvB6Test {

    @Test
    fun `equal repeated settings and negative zero and NaN reach the video engine verbatim and in order`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)

        engine.setVolume(0f)
        engine.setVolume(0f)
        engine.setVolume(-0f)
        engine.setSpeed(Float.NaN)
        engine.setSpeed(Float.NaN)
        engine.setSpeed(-0f)
        engine.setLooping(true)
        engine.setLooping(true)
        engine.pause()
        engine.pause()
        engine.start()
        engine.start()

        assertEquals(
            listOf(
                "setVolume(0.0)", "setVolume(0.0)", "setVolume(-0.0)",
                "setSpeed(NaN)", "setSpeed(NaN)", "setSpeed(-0.0)",
                "setLooping(true)", "setLooping(true)",
                "pause", "pause", "start", "start",
            ),
            video.calls.toList(),
        )
    }

    @Test
    fun `seek targets are forwarded one for one with only the cap applied`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val cap: Long = Long.MAX_VALUE / 1_000_000L

        engine.seekTo(0L)
        engine.seekTo(0L)
        engine.seekTo(cap)
        engine.seekTo(cap + 1)
        engine.seekTo(-1L)
        engine.seekTo(Long.MIN_VALUE)
        engine.seekTo(Long.MAX_VALUE)

        assertEquals(listOf(0L, 0L, cap, cap, 0L, 0L, cap), video.seekTargets)
    }

    private class ThrowingDispose(val inner: ScriptedVideoEngine) : VideoPlaybackEngine by inner {
        override fun dispose() {
            inner.dispose()
            throw IllegalStateException("dispose failed")
        }
    }

    @Test
    fun `a dispose that threw is still the one dispose and a later call forwards nothing`() {
        val scripted = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(ThrowingDispose(scripted))

        assertFailsWith<IllegalStateException> { engine.dispose() }
        engine.dispose()
        engine.dispose()

        assertEquals(1, scripted.disposeCount.get(), "dispose was forwarded again after the first one")
    }

    private class CountingListenerEngine(val inner: ScriptedVideoEngine) : VideoPlaybackEngine by inner {
        var installs: Int = 0
        var detaches: Int = 0
        override fun setListener(listener: VideoPlaybackEngineListener?) {
            if (listener == null) detaches++ else installs++
            inner.setListener(listener)
        }
    }

    @Test
    fun `each setListener call installs exactly once when nothing overlaps`() {
        val scripted = ScriptedVideoEngine()
        val counting = CountingListenerEngine(scripted)
        val engine: PlaybackEngine = bridgeOver(counting)
        val listener = RecordingListener()

        engine.setListener(listener)
        engine.setListener(listener)
        engine.setListener(null)
        engine.setListener(null)

        assertEquals(2, counting.installs, "a sequential call installed more than once")
        assertEquals(2, counting.detaches)
        assertTrue(scripted.current == null)
    }
}
