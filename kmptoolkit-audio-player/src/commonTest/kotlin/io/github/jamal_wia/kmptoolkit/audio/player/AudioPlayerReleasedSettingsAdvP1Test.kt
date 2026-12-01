package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 1, advisor ruling on P1-RELFLOWS. The `AudioPlayer` lifecycle rules now read:
 *
 * "3. A released player is inert, not fatal. Nothing reaches the engine and nothing throws ... The settings calls
 * [setPlaybackSpeed], [setVolume], [setMuted] and [setRepeatMode] still record their value in their flow ... and
 * never reach the engine."
 *
 * "5. ... [stateFlow], [playbackPositionFlow] and [isBufferingFlow] stop changing (apart from rule 4); a settings flow
 * changes only when its own setter is called (rule 3)."
 */
class AudioPlayerReleasedSettingsAdvP1Test {

    private val track: AudioSource = AudioSource.Remote("https://example.test/a.mp3")

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE), StandardTestDispatcher(testScheduler))

    @Test
    fun `a released player still records its settings and reaches no engine`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(track)
            player.play()
            // Control before release: every setter moves its engine counter, so the counters can fail.
            player.setPlaybackSpeed(2f)
            assertEquals(2f, engine.appliedSpeed)
            val pushesBefore: Int = engine.volumePushes.size
            player.setVolume(0.5f)
            assertTrue(engine.volumePushes.size > pushesBefore, "setVolume reached the engine before release")
            player.setMuted(true)
            assertEquals(0f, engine.appliedVolume)
            player.setMuted(false)
            player.setRepeatMode(RepeatMode.One)
            assertTrue(engine.appliedLooping)

            player.release()
            val speed: Float = engine.appliedSpeed
            val volume: Float = engine.appliedVolume
            val pushes: Int = engine.volumePushes.size
            val looping: Boolean = engine.appliedLooping
            val started: Int = engine.started
            val paused: Int = engine.paused
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Idle>(state)

            player.setPlaybackSpeed(100f)
            player.setVolume(-0f)
            player.setMuted(true)
            player.setRepeatMode(RepeatMode.Off)

            assertEquals(player.playbackSpeedRange.endInclusive, player.playbackSpeedFlow.value)
            assertNotEquals(2f, player.playbackSpeedFlow.value, "the speed flow did not move")
            assertEquals(0L, player.volumeFlow.value.toRawBits().toLong(), "the volume flow holds a positive zero")
            assertTrue(player.isMutedFlow.value)
            assertEquals(RepeatMode.Off, player.repeatModeFlow.value)

            assertEquals(speed, engine.appliedSpeed)
            assertEquals(volume, engine.appliedVolume)
            assertEquals(pushes, engine.volumePushes.size)
            assertEquals(looping, engine.appliedLooping)
            assertEquals(started, engine.started)
            assertEquals(paused, engine.paused)
            assertSame(state, player.stateFlow.value)
            assertEquals(0L, player.playbackPositionFlow.value)
            assertFalse(player.isBufferingFlow.value)

            player.prepare(track)
            val error: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(error)
            assertIs<AudioPlayerReleasedException>(error.cause)
        } finally {
            player.release()
        }
    }
}
