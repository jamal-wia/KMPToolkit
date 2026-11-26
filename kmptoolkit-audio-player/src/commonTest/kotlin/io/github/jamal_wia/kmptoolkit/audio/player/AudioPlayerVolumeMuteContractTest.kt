package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Volume and mute (PLAN 3.2, 5.3): the player owns both, folds them into one effective volume for the engine
 * (`0f` while muted) and pushes it while a source is loaded.
 */
class AudioPlayerVolumeMuteContractTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private fun TestScope.newPlayer(engine: RecordingPlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))

    @Test
    fun `a new player is at full volume and unmuted`() = runTest {
        val player: AudioPlayer = newPlayer(RecordingPlaybackEngine())
        assertEquals(1f, player.volumeFlow.value)
        assertFalse(player.isMutedFlow.value)
        player.release()
    }

    @Test
    fun `volume clamps into zero to one`() = runTest {
        val player: AudioPlayer = newPlayer(RecordingPlaybackEngine())
        player.setVolume(0.4f)
        assertEquals(0.4f, player.volumeFlow.value)
        player.setVolume(7f)
        assertEquals(1f, player.volumeFlow.value)
        player.setVolume(-3f)
        assertEquals(0f, player.volumeFlow.value)
        player.setVolume(Float.POSITIVE_INFINITY)
        assertEquals(1f, player.volumeFlow.value)
        player.setVolume(Float.NEGATIVE_INFINITY)
        assertEquals(0f, player.volumeFlow.value)
        player.release()
    }

    @Test
    fun `NaN volume is ignored and the previous volume stays`() = runTest {
        val player: AudioPlayer = newPlayer(RecordingPlaybackEngine())
        player.setVolume(0.3f)
        player.setVolume(Float.NaN)
        assertEquals(0.3f, player.volumeFlow.value)
        player.release()
    }

    @Test
    fun `negative zero becomes plain zero`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.setVolume(-0f)
        assertEquals(0L, player.volumeFlow.value.toRawBits().toLong(), "the flow holds -0f")
        assertEquals(0L, engine.appliedVolume.toRawBits().toLong(), "the engine got -0f")
        // A clamped negative value is the same zero.
        player.setVolume(-1f)
        assertEquals(0L, player.volumeFlow.value.toRawBits().toLong())
        player.release()
    }

    @Test
    fun `muting keeps the volume and unmuting restores it for the engine`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.setVolume(0.6f)
        assertEquals(0.6f, engine.appliedVolume)

        player.setMuted(true)
        assertTrue(player.isMutedFlow.value)
        assertEquals(0.6f, player.volumeFlow.value, "muting must not touch the volume")
        assertEquals(0f, engine.appliedVolume, "the engine hears silence while muted")

        player.setVolume(0.9f)
        assertEquals(0f, engine.appliedVolume, "a volume change while muted stays silent")
        assertEquals(0.9f, player.volumeFlow.value)

        player.setMuted(false)
        assertFalse(player.isMutedFlow.value)
        assertEquals(0.9f, engine.appliedVolume)
        player.release()
    }

    @Test
    fun `the effective volume is pushed after load and while loaded but not while idle`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)

        player.setVolume(0.5f)
        player.setMuted(true)
        player.setMuted(false)
        assertEquals(emptyList(), engine.volumePushes, "nothing is loaded, so nothing reaches the engine")

        player.prepare(source)
        assertEquals(listOf(0.5f), engine.volumePushes, "the load gets the volume exactly once, before Ready")

        player.setVolume(0.25f)
        assertEquals(listOf(0.5f, 0.25f), engine.volumePushes)

        player.unload()
        player.setVolume(0.75f)
        assertEquals(listOf(0.5f, 0.25f), engine.volumePushes, "unloaded again: not pushed")
        player.release()
    }

    @Test
    fun `volume and mute survive prepare and unload and reach the next source`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.setVolume(0.2f)
        player.setMuted(true)

        player.unload()
        assertEquals(0.2f, player.volumeFlow.value)
        assertTrue(player.isMutedFlow.value)

        player.prepare(source)
        assertEquals(0.2f, player.volumeFlow.value)
        assertTrue(player.isMutedFlow.value)
        assertEquals(0f, engine.appliedVolume, "muted state reaches the new source")

        player.setMuted(false)
        assertEquals(0.2f, engine.appliedVolume)
        player.prepare(AudioSource.File("/tmp/other.mp3"))
        assertEquals(0.2f, engine.appliedVolume)
        player.release()
    }

    @Test
    fun `a released player is inert for volume and mute`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.release()
        val pushes: Int = engine.volumePushes.size

        player.setVolume(0.1f)
        player.setMuted(true)

        assertEquals(pushes, engine.volumePushes.size, "no engine call after release")
        assertEquals(PlayerState.Idle, player.stateFlow.value)
    }
}
