package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.RepeatMode
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Real media on the real JavaFX decoder (plan 6.4, JavaFX audio row): the three formats play to `Completed`, repeat,
 * volume, speed and seek behave as the player's contract says. Needs a display; skipped without one unless
 * `-Pjavafx.required=true`. Every wait is a flow wait with a hard bound.
 */
class JavaFxAudioPlaybackRealMediaTest {

    @BeforeTest
    fun setUp() = assumeJavaFxMedia()

    private fun player(): AudioPlayer =
        createJavaFxAudioPlayer(AudioPlayerConfig(positionUpdateIntervalMs = 25L, maxPlaybackSpeed = 4f))

    private fun readyPlayer(asset: String): AudioPlayer {
        val player: AudioPlayer = player()
        val state: PlayerState = player.prepareBlocking(AudioSource.Asset(asset))
        assertIs<PlayerState.Ready>(state, "prepare of $asset")
        return player
    }

    private fun playsToCompleted(asset: String, expectedDurationMs: Long) {
        val player: AudioPlayer = readyPlayer(asset)
        try {
            val ready: PlayerState.Ready = player.stateFlow.value as PlayerState.Ready
            assertTrue(
                kotlin.math.abs(ready.duration - expectedDurationMs) <= 150L,
                "$asset duration ${ready.duration} ms, expected about $expectedDurationMs ms",
            )
            player.play()
            val end: PlayerState = player.awaitEnd()
            assertIs<PlayerState.Completed>(end, "$asset ended as $end")
        } finally {
            player.release()
        }
    }

    @Test
    fun `a WAV plays to Completed`() = playsToCompleted(AudioClips.WAV, AudioClips.WAV_DURATION_MS)

    @Test
    fun `an M4A plays to Completed`() = playsToCompleted(AudioClips.M4A, AudioClips.M4A_DURATION_MS)

    @Test
    fun `an MP3 plays to Completed`() = playsToCompleted(AudioClips.MP3, AudioClips.MP3_DURATION_MS)

    @Test
    fun `a file source plays to Completed`() {
        val directory: File = AudioClips.privateDirectory()
        val player: AudioPlayer = player()
        try {
            val file: File = AudioClips.copyTo(directory, AudioClips.MP3)
            assertIs<PlayerState.Ready>(player.prepareBlocking(AudioSource.File(file.absolutePath)))
            player.play()
            assertIs<PlayerState.Completed>(player.awaitEnd())
        } finally {
            player.release()
            directory.deleteRecursively()
        }
    }

    @Test
    fun `repeat one passes two cycles with no Completed`() {
        val player: AudioPlayer = readyPlayer(AudioClips.WAV)
        try {
            player.setRepeatMode(RepeatMode.One)
            player.play()
            runBlocking {
                withTimeout(HANG_MS) {
                    var previous: Long = 0L
                    var wraps = 0
                    val states: kotlinx.coroutines.Job = launch(start = CoroutineStart.UNDISPATCHED) {
                        player.stateFlow.collect { state: PlayerState ->
                            if (state is PlayerState.Completed || state is PlayerState.Error) {
                                fail("repeat one produced $state")
                            }
                        }
                    }
                    player.playbackPositionFlow.first { position: Long ->
                        if (position < previous - WRAP_DROP_MS) wraps++
                        previous = position
                        wraps >= 2
                    }
                    states.cancel()
                }
            }
            assertIs<PlayerState.Playing>(player.stateFlow.value)
            assertEquals(RepeatMode.One, player.repeatModeFlow.value)
        } finally {
            player.release()
        }
    }

    @Test
    fun `volume zero and one change nothing in the state`() {
        val player: AudioPlayer = readyPlayer(AudioClips.M4A)
        try {
            player.play()
            runBlocking { withTimeout(HANG_MS) { player.stateFlow.first { it is PlayerState.Playing } } }
            player.setVolume(0f)
            assertEquals(0f, player.volumeFlow.value)
            assertIs<PlayerState.Playing>(player.stateFlow.value)
            player.setVolume(1f)
            assertEquals(1f, player.volumeFlow.value)
            player.setMuted(true)
            player.setMuted(false)
            assertIs<PlayerState.Playing>(player.stateFlow.value)
            assertIs<PlayerState.Completed>(player.awaitEnd())
        } finally {
            player.release()
        }
    }

    @Test
    fun `speed one and a half holds after a pause and a resume`() {
        val player: AudioPlayer = readyPlayer(AudioClips.M4A)
        try {
            player.setPlaybackSpeed(1.5f)
            player.play()
            runBlocking { withTimeout(HANG_MS) { player.playbackPositionFlow.first { it > 100L } } }
            player.pause()
            runBlocking { withTimeout(HANG_MS) { player.stateFlow.first { it is PlayerState.Paused } } }
            player.play()
            assertEquals(1.5f, player.playbackSpeedFlow.value)
            assertIs<PlayerState.Completed>(player.awaitEnd())
            assertEquals(1.5f, player.playbackSpeedFlow.value)
        } finally {
            player.release()
        }
    }

    @Test
    fun `a seek while playing stays Playing and the track then completes`() {
        val player: AudioPlayer = readyPlayer(AudioClips.M4A)
        try {
            player.play()
            runBlocking { withTimeout(HANG_MS) { player.playbackPositionFlow.first { it > 200L } } }
            val seen: MutableList<String> = mutableListOf()
            runBlocking {
                withTimeout(HANG_MS) {
                    val watcher = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        player.stateFlow.first { state: PlayerState ->
                            seen += state::class.simpleName.orEmpty()
                            state is PlayerState.Completed || state is PlayerState.Error || state is PlayerState.Paused
                        }
                    }
                    player.seekTo(AudioClips.M4A_DURATION_MS - 1_000L)
                    val end: PlayerState = watcher.await()
                    assertIs<PlayerState.Completed>(end, "after the seek the states were $seen")
                }
            }
        } finally {
            player.release()
        }
    }

    private companion object {
        const val WRAP_DROP_MS: Long = 300L
    }
}
