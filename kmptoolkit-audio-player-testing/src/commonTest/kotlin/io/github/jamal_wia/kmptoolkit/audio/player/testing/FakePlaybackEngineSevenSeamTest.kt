package io.github.jamal_wia.kmptoolkit.audio.player.testing

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.RepeatMode
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** The 7.0 members of [FakePlaybackEngine] (PLAN 3.3), driven through the real player the way a consumer's test does. */
class FakePlaybackEngineSevenSeamTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private fun TestScope.newPlayer(engine: FakePlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))

    @Test
    fun `the defaults are full volume no looping and nothing disposed`() {
        val engine = FakePlaybackEngine()
        assertEquals(1f, engine.appliedVolume)
        assertFalse(engine.isLooping)
        assertEquals(0, engine.disposeCount)
        assertEquals(0f..Float.POSITIVE_INFINITY, engine.supportedSpeedRange)
    }

    @Test
    fun `the player pushes the effective volume and looping into the fake`() = runTest {
        val engine = FakePlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.setVolume(0.4f)
        player.setRepeatMode(RepeatMode.One)
        player.prepare(source)
        assertEquals(0.4f, engine.appliedVolume)
        assertTrue(engine.isLooping)

        player.setMuted(true)
        assertEquals(0f, engine.appliedVolume, "the effective volume is 0f while muted")
        player.setMuted(false)
        assertEquals(0.4f, engine.appliedVolume)
        player.setRepeatMode(RepeatMode.Off)
        assertFalse(engine.isLooping)
        player.release()
    }

    @Test
    fun `the supported speed range given to the fake becomes the player's range`() = runTest {
        val engine = FakePlaybackEngine(supportedSpeedRange = 0.5f..2f)
        val player: AudioPlayer = newPlayer(engine)
        assertEquals(0.5f..2f, player.playbackSpeedRange)
        player.setPlaybackSpeed(5f)
        assertEquals(2f, player.playbackSpeedFlow.value)
        player.release()
    }

    @Test
    fun `release disposes the fake exactly once even when called repeatedly`() = runTest {
        val engine = FakePlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.unload()
        assertEquals(0, engine.disposeCount)
        player.release()
        player.release()
        assertEquals(1, engine.disposeCount)
        assertEquals(1, engine.releaseCount.coerceAtMost(1))
    }

    @Test
    fun `setBuffering reaches the player and does nothing without a listener`() = runTest {
        val engine = FakePlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        engine.setBuffering(true)
        assertTrue(player.isBufferingFlow.value)
        engine.setBuffering(false)
        assertFalse(player.isBufferingFlow.value)
        player.release()
        engine.setBuffering(true) // detached: nothing to report to, must not throw
        assertFalse(player.isBufferingFlow.value)
    }

    @Test
    fun `completePlayback while looping rewinds and reports nothing`() = runTest {
        val engine = FakePlaybackEngine(durationMs = 4_000L)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.setRepeatMode(RepeatMode.One)
        player.play()
        engine.advancePositionTo(4_000L)

        engine.completePlayback()

        assertEquals(0L, engine.positionMs)
        assertTrue(player.stateFlow.value is PlayerState.Playing, "state ${player.stateFlow.value}")
        player.release()
    }

    @Test
    fun `completePlayback without looping still completes the player`() = runTest {
        val engine = FakePlaybackEngine(durationMs = 4_000L)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()

        engine.completePlayback()

        assertEquals(PlayerState.Completed(4_000L), player.stateFlow.value)
        player.release()
    }
}
