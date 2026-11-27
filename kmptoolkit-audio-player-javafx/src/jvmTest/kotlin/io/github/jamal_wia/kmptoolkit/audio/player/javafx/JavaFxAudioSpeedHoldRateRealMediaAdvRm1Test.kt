package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Competition unit RM, round 1 (real media, macOS): the rate of the documented macOS speed hold on the audio path, per format.
 *
 * Contract: docs/kmptoolkit-video-player-javafx/05-platform-notes.md, "Known issue: a speed set while paused can leave the
 * playhead at 0 on macOS": "a speed set while paused (or before load), then `seekTo(0)` and `play()`, left the player `Playing`
 * with the playhead at 0 in about one play in five (13 of 60 and 11 of 60 probe trials)"; "a `seekTo` of the current position
 * recovers it in about a second". docs/kmptoolkit-audio-player-javafx/05-platform-notes.md defers to those rules. A rate clearly
 * above the documented one is a finding: each format is bounded by [MAX_HELD] of [TRIALS] (at a true rate of one in five,
 * [MAX_HELD] or more of [TRIALS] has a probability of about 3 %).
 *
 * One trial: playing at normal speed, `pause()`, `setPlaybackSpeed(2)`, `seekTo(0)`, `play()`, then HELD when the playhead does
 * not advance 300 ms within 4 s; a held trial is recovered with a seek to where it stands, and that recovery must work.
 */
class JavaFxAudioSpeedHoldRateRealMediaAdvRm1Test {

    private lateinit var directory: File
    private val players: MutableList<AudioPlayer> = mutableListOf()

    @BeforeTest
    fun setUp() {
        assumeJavaFxMedia()
        directory = AudioClips.privateDirectory()
    }

    @AfterTest
    fun tearDown() {
        players.forEach { it.release() }
        if (::directory.isInitialized) directory.deleteRecursively()
    }

    private fun measure(format: String, source: AudioSource) {
        val player: AudioPlayer =
            createJavaFxAudioPlayer(AudioPlayerConfig(positionUpdateIntervalMs = 25L, maxPlaybackSpeed = 4f)).also { players += it }
        assertIs<PlayerState.Ready>(player.prepareBlocking(source))
        val held: MutableList<Int> = mutableListOf()
        var unrecovered = 0
        for (trial in 0 until TRIALS) {
            player.setPlaybackSpeed(1f)
            player.play()
            assertTrue(player.playheadMoves(advanceMs = 300L, windowMs = 4_000L), "$format trial $trial: the normal-speed setup never moved")
            player.pause()
            player.setPlaybackSpeed(2f)
            player.seekTo(0L)
            player.play()
            if (!player.playheadMoves(advanceMs = 300L, windowMs = 4_000L)) {
                held += trial
                if (!player.recoverHeld()) unrecovered++
            }
            player.pause()
        }
        val line = "$format: held ${held.size} of $TRIALS $held, not recovered by a seek $unrecovered"
        println("ADV-RM1-HOLD $line")
        assertTrue(held.size < MAX_HELD && unrecovered == 0, "speed set while paused, seekTo(0), play(): $line (documented: about one in five)")
    }

    @Test
    fun `an M4A holds no more often than documented`() = measure("m4a", AudioSource.Asset(AudioClips.M4A))

    @Test
    fun `an MP3 holds no more often than documented`() =
        measure("mp3", AudioSource.File(GeneratedMedia.longMp3(File(directory, "hold.mp3"), 4).absolutePath))

    @Test
    fun `a WAV holds no more often than documented`() =
        measure("wav", AudioSource.File(GeneratedMedia.toneWav(File(directory, "hold.wav"), 4_000L).absolutePath))

    private companion object {
        const val TRIALS: Int = 20
        const val MAX_HELD: Int = 8
    }
}
