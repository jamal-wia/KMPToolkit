package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Adversarial round 5, unit B, character hostile-engine: a video engine whose `setListener` throws once.
 *
 * Sentences checked: PlaybackEngine.setListener "Installs the callback sink ..., replacing any previous one. Passing
 * `null` detaches"; PlaybackEngine "Never call the listener after release returns" and the bridge's own fence (the
 * `Forwarder` comment: "A detached forwarder drops callbacks that start after the swap"): once a `setListener` call has
 * returned normally, a listener that was replaced or detached gets nothing, whatever an earlier call that threw did.
 */
class BridgeRefusedInstallAdvB5Test {

    /** Keeps every listener it was ever given, so a test can fire a callback "queued on a platform thread" later. */
    private class ThrowingSetListenerVideo : VideoPlaybackEngine {
        val everInstalled: CopyOnWriteArrayList<VideoPlaybackEngineListener> = CopyOnWriteArrayList()
        val failNext: AtomicBoolean = AtomicBoolean(false)

        override fun setListener(listener: VideoPlaybackEngineListener?) {
            if (failNext.compareAndSet(true, false)) throw IllegalStateException("setListener refused")
            if (listener != null) everInstalled += listener
        }

        override suspend fun load(source: VideoSource) = Unit
        override fun start() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setLooping(looping: Boolean) = Unit
        override fun durationMs(): Long = 0L
        override fun positionMs(): Long = 0L
        override fun bufferedPositionMs(): Long = 0L
        override fun release() = Unit
        override fun dispose() = Unit
    }

    @Test
    fun `after a refused install the same listener can be installed again and hears once per event`() {
        val video = ThrowingSetListenerVideo()
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = RecordingListener()
        video.failNext.set(true)
        assertFailsWith<IllegalStateException> { engine.setListener(listener) }
        engine.setListener(listener)
        val live: VideoPlaybackEngineListener = video.everInstalled.last()
        live.onCompleted()
        assertEquals(listOf("completed"), listener.events.toList(), "control: the retried install is live")
        // every forwarder ever handed to the video engine fires; the listener must hear each event once
        video.everInstalled.forEach { it.onBufferingChanged(true) }
        assertEquals(1, listener.events.count { it == "buffering=true" }, "events ${listener.events.toList()}")
    }
}
