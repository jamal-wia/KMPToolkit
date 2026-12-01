package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/**
 * PLAN 5.3 "Settings are the player's": an engine that forgets speed, volume and looping on every `load` still
 * ends up with them, and before `Ready` is published.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerSettingsAfterLoadTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    @Test
    fun `speed volume and looping reach an engine that forgets them on load and arrive before Ready`() = runTest {
        val engine = RecordingPlaybackEngine()
        // The engine forgets everything when a load finishes, like a fresh native handle.
        engine.afterLoad = {
            engine.appliedSpeed = 1f
            engine.appliedVolume = 1f
            engine.appliedLooping = false
        }
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        val atReady: MutableList<Triple<Float, Float, Boolean>> = mutableListOf()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            player.stateFlow.collect { state: PlayerState ->
                if (state is PlayerState.Ready) atReady += Triple(engine.appliedSpeed, engine.appliedVolume, engine.appliedLooping)
            }
        }
        player.setPlaybackSpeed(1.5f)
        player.setVolume(0.4f)
        player.setRepeatMode(RepeatMode.One)

        player.prepare(source)

        assertEquals(listOf(Triple(1.5f, 0.4f, true)), atReady, "what the engine held when Ready was published")
        player.release()
    }

    @Test
    fun `a muted player hands the engine silence on every load`() = runTest {
        val engine = RecordingPlaybackEngine()
        engine.afterLoad = { engine.appliedVolume = 1f }
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        player.setVolume(0.8f)
        player.setMuted(true)
        player.prepare(source)
        assertEquals(0f, engine.appliedVolume)
        player.unload()
        player.prepare(source)
        assertEquals(0f, engine.appliedVolume)
        assertTrue(player.isMutedFlow.value)
        player.release()
    }
}
