package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

/** PLAN 5.3 "Seek cap": the player never hands an engine a position above `Long.MAX_VALUE / 1_000_000`. */
class AudioPlayerSeekCapTest {

    private val cap: Long = Long.MAX_VALUE / 1_000_000L

    @Test
    fun `a relative skip in a source of unknown length is capped for the engine`() = runTest {
        val engine = RecordingPlaybackEngine(duration = 0L)
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        player.prepare(AudioSource.Remote("https://example.test/live.mp3"))

        player.seekForward(Long.MAX_VALUE)

        assertEquals(cap, engine.seekTargets.last())
        assertTrue(engine.seekTargets.all { it in 0L..cap }, "every target is inside the engine range: ${engine.seekTargets}")
        player.release()
    }

    @Test
    fun `a relative skip backwards from a huge position never goes below zero`() = runTest {
        val engine = RecordingPlaybackEngine(duration = 0L)
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        player.prepare(AudioSource.Remote("https://example.test/live.mp3"))
        engine.position = Long.MAX_VALUE

        player.seekBackward(Long.MAX_VALUE)
        player.seekForward(Long.MAX_VALUE)

        assertTrue(engine.seekTargets.all { it in 0L..cap }, "${engine.seekTargets}")
        player.release()
    }

    @Test
    fun `an absolute seek in a source of known length stays inside the length`() = runTest {
        val engine = RecordingPlaybackEngine(duration = 5_000L)
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        player.prepare(AudioSource.Remote("https://example.test/track.mp3"))

        player.seekTo(Long.MAX_VALUE)

        assertEquals(5_000L, engine.seekTargets.last())
        player.release()
    }
}
