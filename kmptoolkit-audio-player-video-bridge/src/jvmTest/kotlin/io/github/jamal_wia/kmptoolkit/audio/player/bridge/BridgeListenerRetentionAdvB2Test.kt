package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Adversarial round 2, unit B, character lifecycle-chaos: a listener the engine no longer needs is not kept alive by it.
 *
 * Contract (PlaybackEngine.setListener): a replaced listener is gone ("replacing any previous one"), `null` detaches.
 * A screen that is replaced or closed must be collectable while the engine lives on (the engine outlives the screens
 * of a player that is `unload`ed instead of released).
 */
class BridgeListenerRetentionAdvB2Test {

    private class Screen : PlaybackEngineListener {
        var calls: Int = 0
        override fun onCompleted() { calls++ }
        override fun onFailed(cause: Throwable) { calls++ }
        override fun onBufferingChanged(isBuffering: Boolean) { calls++ }
    }

    private fun collected(reference: WeakReference<*>): Boolean {
        val step = CountDownLatch(1)
        var tries = 0
        while (reference.get() != null && tries++ < 200) {
            System.gc()
            step.await(50L, TimeUnit.MILLISECONDS)
        }
        return reference.get() == null
    }

    private fun install(engine: PlaybackEngine): WeakReference<Screen> {
        val screen = Screen()
        engine.setListener(screen)
        return WeakReference(screen)
    }

    @Test
    fun `a replaced listener and a detached listener are collectable while the engine lives`() {
        val video = FakeVideoPlaybackEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val replaced: WeakReference<Screen> = install(engine)
        val second = Screen()
        engine.setListener(second)
        assertTrue(collected(replaced), "a replaced listener is still reachable from the engine")
        val detached: WeakReference<Screen> = install(engine)
        engine.setListener(null)
        assertTrue(collected(detached), "a detached listener is still reachable from the engine")
        // control: the current listener is held (the check can fail) and still hears
        video.completePlayback()
        assertEquals(0, second.calls, "second was replaced and must stay silent")
        val live = Screen()
        engine.setListener(live)
        video.completePlayback()
        assertEquals(1, live.calls)
        val liveRef: WeakReference<Screen> = WeakReference(live)
        System.gc()
        assertTrue(liveRef.get() != null, "control: the live listener is strongly held by this test")
    }

    @Test
    fun `a listener of a disposed engine that was detached first is collectable`() {
        val video = FakeVideoPlaybackEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val ref: WeakReference<Screen> = install(engine)
        engine.setListener(null)
        engine.release()
        engine.dispose()
        assertEquals(1, video.disposeCount)
        assertTrue(collected(ref), "a detached listener survives dispose")
    }
}
