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
 * Competition unit RM, round 1 (real media, macOS): everyday transport flows of the JavaFX audio player at a speed other
 * than 1, through the public `AudioPlayer` only. Each flow is repeated and a trial is HELD when the player is `Playing` but
 * its published playhead does not advance 300 ms within 5 s. A held trial is recovered (a seek to where it stands, the
 * documented cure) so that it cannot carry into the next one.
 *
 * Contract: docs/kmptoolkit-audio-player/04-api-reference.md (`play()` "starts position polling" and enters `Playing`;
 * `setPlaybackSpeed` "on the next `play()`"), docs/kmptoolkit-video-player-javafx/05-platform-notes.md, "Playback speed": a
 * speed written right after the engine's own seek to the start left the playhead standing still "once in 120 rounds", a
 * resume with no seek pending gives the speed once the playhead has moved, a seek pending gives it as one away-and-back. The
 * known issue (a speed set while paused, then `seekTo(0)` and `play()`, about one in five) is the documented upper rate of
 * any of these flows; every flow below is bounded by [MAX_HELD] of [TRIALS].
 */
class JavaFxAudioSpeedResumeRealMediaAdvRm1Test {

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

    private fun player(): AudioPlayer =
        createJavaFxAudioPlayer(AudioPlayerConfig(positionUpdateIntervalMs = 25L, maxPlaybackSpeed = 4f)).also { players += it }

    private fun wav(name: String, durationMs: Long): AudioSource =
        AudioSource.File(GeneratedMedia.toneWav(File(directory, name), durationMs).absolutePath)

    private class Tally(val flow: String) {
        val held: MutableList<Int> = mutableListOf()
        var unrecovered: Int = 0
        fun report(): String = "$flow: held ${held.size} of $TRIALS $held, not recovered $unrecovered"
    }

    private fun AudioPlayer.check(tally: Tally, trial: Int) {
        assertIs<PlayerState.Playing>(stateFlow.value, "${tally.flow} trial $trial")
        if (!playheadMoves()) {
            tally.held += trial
            if (!recoverHeld()) tally.unrecovered++
        }
    }

    private fun verdict(tally: Tally) {
        println("ADV-RM1 ${tally.report()}")
        assertTrue(tally.held.size <= MAX_HELD, "the playhead stood still while Playing: ${tally.report()}")
    }

    /** A podcast app: the speed is chosen once, then each new track is prepared and played (no seek by the caller). */
    @Test
    fun `the first play of each new track at twice the speed moves the playhead`() {
        val player: AudioPlayer = player()
        val sources: List<AudioSource> = listOf(wav("a.wav", 6_000L), wav("b.wav", 6_000L))
        player.setPlaybackSpeed(SPEED)
        val tally = Tally("first play after prepare")
        for (trial in 0 until TRIALS) {
            assertIs<PlayerState.Ready>(player.prepareBlocking(sources[trial % 2]), "prepare $trial")
            player.play()
            player.check(tally, trial)
        }
        verdict(tally)
    }

    /** `play()` from `Completed` "starts over from 0, like `replay()`", at the chosen speed. */
    @Test
    fun `play from Completed at twice the speed moves the playhead`() {
        val player: AudioPlayer = player()
        assertIs<PlayerState.Ready>(player.prepareBlocking(wav("short.wav", 1_500L)))
        player.setPlaybackSpeed(SPEED)
        val tally = Tally("play from Completed")
        player.play()
        assertIs<PlayerState.Completed>(player.awaitEnd(), "setup")
        for (trial in 0 until TRIALS) {
            player.play()
            player.check(tally, trial)
            assertIs<PlayerState.Completed>(player.awaitEnd(), "trial $trial end")
        }
        verdict(tally)
    }

    /** `stop()` then `play()`: back to the start and playing at the chosen speed. */
    @Test
    fun `stop then play at twice the speed moves the playhead`() {
        val player: AudioPlayer = player()
        assertIs<PlayerState.Ready>(player.prepareBlocking(wav("long.wav", 10_000L)))
        player.setPlaybackSpeed(SPEED)
        val tally = Tally("stop then play")
        for (trial in 0 until TRIALS) {
            player.play()
            player.check(tally, trial)
            player.stop()
            userRest(REST_MS)
        }
        verdict(tally)
    }

    /** Scrubbing while paused: pause, seek, rest, play. */
    @Test
    fun `a seek while paused then play at twice the speed moves the playhead`() {
        val player: AudioPlayer = player()
        assertIs<PlayerState.Ready>(player.prepareBlocking(wav("long.wav", 10_000L)))
        player.setPlaybackSpeed(SPEED)
        val tally = Tally("seek while paused then play")
        player.play()
        assertTrue(player.playheadMoves(), "setup")
        for (trial in 0 until TRIALS) {
            player.pause()
            player.seekTo(1_000L + (trial % 5) * 1_500L)
            userRest(REST_MS)
            player.play()
            player.check(tally, trial)
        }
        verdict(tally)
    }

    /** A seek out of `Completed` gives `Paused`; `play()` resumes from there at the chosen speed. */
    @Test
    fun `a seek from Completed then play at twice the speed moves the playhead`() {
        val player: AudioPlayer = player()
        assertIs<PlayerState.Ready>(player.prepareBlocking(wav("mid.wav", 2_500L)))
        player.setPlaybackSpeed(SPEED)
        val tally = Tally("seek from Completed then play")
        player.play()
        assertIs<PlayerState.Completed>(player.awaitEnd(), "setup")
        for (trial in 0 until TRIALS) {
            player.seekTo(500L)
            assertIs<PlayerState.Paused>(player.stateFlow.value, "trial $trial")
            player.play()
            player.check(tally, trial)
            assertIs<PlayerState.Completed>(player.awaitEnd(), "trial $trial end")
        }
        verdict(tally)
    }

    /** Plain pause and resume at twice the speed, the commonest flow of all. */
    @Test
    fun `pause and resume at twice the speed moves the playhead`() {
        val player: AudioPlayer = player()
        assertIs<PlayerState.Ready>(player.prepareBlocking(wav("long.wav", 30_000L)))
        player.setPlaybackSpeed(SPEED)
        val tally = Tally("pause and resume")
        player.play()
        assertTrue(player.playheadMoves(), "setup")
        for (trial in 0 until TRIALS) {
            player.pause()
            userRest(REST_MS)
            player.play()
            player.check(tally, trial)
        }
        verdict(tally)
    }

    private companion object {
        const val TRIALS: Int = 12
        const val MAX_HELD: Int = 1
        const val SPEED: Float = 2f
        const val REST_MS: Long = 300L
    }
}
