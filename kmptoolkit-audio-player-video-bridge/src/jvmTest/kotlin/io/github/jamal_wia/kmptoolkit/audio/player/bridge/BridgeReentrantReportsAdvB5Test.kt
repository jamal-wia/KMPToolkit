package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 5, unit B, character hostile-engine: a video engine that reports a failure, a completion or a stall
 * from INSIDE one of the calls the player makes (the contract allows the listener to be called "from inside one of
 * these calls and while the engine holds a lock of its own"), through the real player over the bridge.
 *
 * Sentences checked: PlaybackEngineListener.onFailed "Also honoured when it arrives after load has returned but before the
 * player has published Ready: the player then ends in Error, never in Ready"; PlaybackEngine "Never call the listener after
 * release returns" (a report made inside release for a source the player dropped must not revive the player);
 * AudioPlayer.unload "after unload the state is Idle".
 */
class BridgeReentrantReportsAdvB5Test {

    private class HookVideo : VideoPlaybackEngine {
        private val listener: AtomicReference<VideoPlaybackEngineListener?> = AtomicReference(null)
        val hooks: MutableMap<String, () -> Unit> = java.util.concurrent.ConcurrentHashMap()
        val calls: java.util.concurrent.CopyOnWriteArrayList<String> = java.util.concurrent.CopyOnWriteArrayList()

        fun reach(name: String) {
            calls += name
            hooks[name]?.invoke()
        }

        fun fire(kind: String) {
            val l: VideoPlaybackEngineListener = listener.get() ?: return
            when (kind) {
                "failed" -> l.onFailed(IllegalStateException("reported inside a call"))
                "completed" -> l.onCompleted()
                "stall" -> l.onBufferingChanged(true)
            }
        }

        override fun setListener(listener: VideoPlaybackEngineListener?) { this.listener.set(listener) }
        override suspend fun load(source: VideoSource) { reach("load") }
        override fun start() = reach("start")
        override fun pause() = reach("pause")
        override fun seekTo(positionMs: Long) = reach("seekTo")
        override fun setSpeed(speed: Float) = reach("setSpeed")
        override fun setVolume(volume: Float) = reach("setVolume")
        override fun setLooping(looping: Boolean) = reach("setLooping")
        override fun durationMs(): Long { reach("durationMs"); return 5_000L }
        override fun positionMs(): Long = 0L
        override fun bufferedPositionMs(): Long = 0L
        override fun release() = reach("release")
        override fun dispose() = reach("dispose")
    }

    private fun playerOver(video: HookVideo): AudioPlayer = createAudioPlayer(
        engine = bridgeOver(video, mapFailure = { it }),
        config = AudioPlayerConfig(loadTimeout = Duration.INFINITE, positionUpdateIntervalMs = 25L),
    )

    private fun prepare(player: AudioPlayer): PlayerState {
        runBlocking { withTimeout(10_000L) { player.prepare(AudioSource.Remote("https://example.test/a.mp3")) } }
        return player.stateFlow.value
    }

    @Test
    fun `control - a silent engine prepares to Ready and the hook points are all reached`() {
        val video = HookVideo()
        val player: AudioPlayer = playerOver(video)
        try {
            assertIs<PlayerState.Ready>(prepare(player))
            for (name in listOf("setSpeed", "setVolume", "setLooping", "durationMs")) {
                assertTrue(name in video.calls, "control: the player never called $name while preparing: ${video.calls}")
            }
        } finally {
            player.release()
        }
    }

    @Test
    fun `a failure reported inside a settings push before Ready ends the prepare in Error and never Ready`() {
        for (hook in listOf("setSpeed", "setVolume", "setLooping", "durationMs")) {
            val video = HookVideo()
            video.hooks[hook] = { video.fire("failed") }
            val player: AudioPlayer = playerOver(video)
            try {
                val state: PlayerState = prepare(player)
                assertIs<PlayerState.Error>(state, "failure inside $hook: state $state")
                assertEquals("reported inside a call", state.cause.message, "failure inside $hook")
            } finally {
                player.release()
            }
        }
    }

    @Test
    fun `a failure reported inside start pause or seekTo of a playing player ends in Error`() {
        for (hook in listOf("start", "pause", "seekTo")) {
            val video = HookVideo()
            val player: AudioPlayer = playerOver(video)
            try {
                assertIs<PlayerState.Ready>(prepare(player))
                video.hooks[hook] = { video.fire("failed") }
                player.play()
                if (hook == "pause") player.pause()
                if (hook == "seekTo") player.seekTo(1_000L)
                val state: PlayerState = player.stateFlow.value
                assertIs<PlayerState.Error>(state, "failure inside $hook: state $state")
            } finally {
                player.release()
            }
        }
    }

    @Test
    fun `a report made inside the release of unload does not revive the player`() {
        for (kind in listOf("failed", "completed", "stall")) {
            val video = HookVideo()
            val player: AudioPlayer = playerOver(video)
            try {
                assertIs<PlayerState.Ready>(prepare(player))
                player.play()
                video.hooks["release"] = { video.fire(kind) }
                player.unload()
                val state: PlayerState = player.stateFlow.value
                assertEquals(PlayerState.Idle, state, "a $kind report inside release changed the state after unload")
                assertTrue("release" in video.calls, "control: the engine was released")
            } finally {
                player.release()
            }
        }
    }

    @Test
    fun `a report made inside the release of player release is not delivered`() {
        for (kind in listOf("failed", "completed", "stall")) {
            val video = HookVideo()
            val player: AudioPlayer = playerOver(video)
            assertIs<PlayerState.Ready>(prepare(player))
            video.hooks["release"] = { video.fire(kind) }
            player.release()
            assertEquals(PlayerState.Idle, player.stateFlow.value, "a $kind report inside release changed the final state")
            assertTrue("release" in video.calls && "dispose" in video.calls, "control: release and dispose reached the engine: ${video.calls}")
        }
    }
}
