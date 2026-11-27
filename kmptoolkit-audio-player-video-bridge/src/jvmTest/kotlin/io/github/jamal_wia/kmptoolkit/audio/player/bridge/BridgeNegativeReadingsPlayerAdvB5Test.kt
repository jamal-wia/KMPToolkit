package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 5, unit B, character hostile-engine: what a consumer of the real player reads when the video engine
 * under the bridge answers a negative playhead and length. Same sentence as [BridgeNegativeReadingsAdvB5Test]
 * (PlaybackEngine: "never a negative or NaN-derived value"), observed at the player's public flows.
 */
class BridgeNegativeReadingsPlayerAdvB5Test {

    private class NegativeVideo : VideoPlaybackEngine {
        override fun setListener(listener: VideoPlaybackEngineListener?) = Unit
        override suspend fun load(source: VideoSource) = Unit
        override fun start() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setLooping(looping: Boolean) = Unit
        override fun durationMs(): Long = -1L
        override fun positionMs(): Long = -1L
        override fun bufferedPositionMs(): Long = 0L
        override fun release() = Unit
        override fun dispose() = Unit
    }

    @Test
    fun `a player over an engine that answers minus one never shows a negative length or position`() {
        val player: AudioPlayer = createAudioPlayer(
            engine = bridgeOver(NegativeVideo()),
            config = AudioPlayerConfig(loadTimeout = Duration.INFINITE, positionUpdateIntervalMs = 20L),
        )
        try {
            runBlocking { withTimeout(10_000L) { player.prepare(AudioSource.Remote("https://example.test/a.mp3")) } }
            val prepared: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Ready>(prepared, "state after prepare: $prepared")
            assertTrue(prepared.duration >= 0L, "Ready carries the negative length ${prepared.duration}")
            player.play()
            val playing: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Playing>(playing, "state after play: $playing")
            assertTrue(playing.currentPosition >= 0L, "Playing carries the negative position ${playing.currentPosition}")
            assertTrue(player.playbackPositionFlow.value >= 0L, "the position flow shows ${player.playbackPositionFlow.value}")
        } finally {
            player.release()
        }
    }
}
