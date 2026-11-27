// Command: cd /Users/admin/Projects/KMPToolkit/.claude/worktrees/adv-b-r7 && cp /Users/admin/Projects/KMPToolkit/.claude/specs/release-7-0-0/adversarial/B/suspects/r7-S3.kt kmptoolkit-audio-player-video-bridge/src/jvmTest/kotlin/io/github/jamal_wia/kmptoolkit/audio/player/bridge/BridgeStoredThenRefusedInstallAdvB7Test.kt && ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-audio-player-video-bridge:jvmTest --rerun --tests '*BridgeStoredThenRefusedInstallAdvB7Test'
// Observed on adv-b-r7 (base 99001e571): 1 of 2 fails (the control passes), 3 of 3 runs, deterministic. Remove the copied file afterwards (never commit it).
package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.testsupport.stateCell
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Adversarial round 7, unit B, character contract-lawyer: a video engine that stores the listener and only then throws
 * from `setListener` (a legal order: nothing in `VideoPlaybackEngine` says the install is atomic).
 *
 * Sentences: `videoBackedPlaybackEngine` KDoc "`setListener` switches the replaced forwarder off even when the video
 * engine throws from the install; the exception propagates and the engine holds no live forwarder until a later call
 * installs one"; docs/kmptoolkit-audio-player-video-bridge/01-overview.md, `setListener` row: "(the exception propagates
 * and the engine holds no live listener until a later call installs one)".
 */
class BridgeStoredThenRefusedInstallAdvB7Test {

    private class StoresThenThrowsVideo : VideoPlaybackEngine {
        var held: VideoPlaybackEngineListener? by stateCell(null)
        var failNext: Boolean by stateCell(false)

        override fun setListener(listener: VideoPlaybackEngineListener?) {
            held = listener
            if (failNext) {
                failNext = false
                throw IllegalStateException("setListener refused after storing")
            }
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
    fun `a forwarder the video engine stored before it threw is not live`() {
        val video = StoresThenThrowsVideo()
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = RecordingListener()
        video.failNext = true
        assertFailsWith<IllegalStateException> { engine.setListener(listener) }
        val stored: VideoPlaybackEngineListener = video.held ?: error("control: the video engine stored the forwarder")

        stored.onCompleted()
        stored.onBufferingChanged(true)

        assertEquals(emptyList(), listener.events.toList(), "the engine holds a live forwarder after the install threw")
    }

    @Test
    fun `control a forwarder installed without a throw is live`() {
        val video = StoresThenThrowsVideo()
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = RecordingListener()
        engine.setListener(listener)
        video.held!!.onCompleted()
        assertEquals(listOf("completed"), listener.events.toList(), "control: the harness delivers to a live forwarder")
    }
}
