package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.RepeatMode
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Competition unit RM, round 1 (real media, macOS): the speed a consumer chose is the speed the media actually plays at
 * after every everyday transport flow, on a long WAV and a long MP3, through the public `AudioPlayer` only.
 *
 * Contract: docs/kmptoolkit-audio-player/04-api-reference.md, `playbackSpeedFlow` is the "rate in effect" and
 * `setPlaybackSpeed` is "pushed to the platform immediately while playing, on the next `play()` otherwise"; `RepeatMode.One`:
 * "the restarted source plays at the chosen speed, also on a platform that resets the rate when it starts".
 * docs/kmptoolkit-video-player-javafx/05-platform-notes.md, "Playback speed": after a resume or a seek the speed is given once
 * the playhead has moved about 200 ms (after a seek no sooner than 300 ms), after a wrap about 0.55 s later.
 *
 * WAV only: on an MP3 every flow that seeks to the start and plays at a speed other than 1 (`play()` from `Completed`,
 * `stop()` then `play()`) meets the documented macOS hold ("a speed set while paused (or before load), then `seekTo(0)` and
 * `play()`", about one play in five), so an MP3 arm could not hold an honest zero bound.
 *
 * One measurement: after the flow and a settle of [SETTLE_MS] of real time, the media the published playhead covers during a
 * user rest of [WINDOW_MS] must exceed [MIN_COVERED_MS] (at twice the speed it is about 2 x [WINDOW_MS]; at normal speed about
 * [WINDOW_MS]). A playhead that does not move at all is reported as HELD.
 */
class JavaFxAudioEffectiveSpeedRealMediaAdvRm1Test {

    private lateinit var directory: File
    private val players: MutableList<AudioPlayer> = mutableListOf()
    private val failures: MutableList<String> = mutableListOf()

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

    private fun source(format: String, name: String, seconds: Int): AudioSource {
        val file: File = when (format) {
            "wav" -> GeneratedMedia.toneWav(File(directory, "$name.wav"), seconds * 1_000L)
            else -> GeneratedMedia.longMp3(File(directory, "$name.mp3"), seconds)
        }
        return AudioSource.File(file.absolutePath)
    }

    /** Media covered by the playhead during [WINDOW_MS] of real time, after [SETTLE_MS]; -1 when it never moved. */
    private fun AudioPlayer.covered(): Long {
        if (!playheadMoves()) return -1L
        userRest(SETTLE_MS)
        val before: Long = playbackPositionFlow.value
        userRest(WINDOW_MS)
        return playbackPositionFlow.value - before
    }

    private fun record(format: String, flow: String, trial: Int, covered: Long, player: AudioPlayer) {
        val line = "$format/$flow trial $trial covered $covered ms of media in $WINDOW_MS ms"
        println("ADV-RM1-SPEED $line")
        if (covered < MIN_COVERED_MS) {
            failures += line
            if (covered < 0L) player.recoverHeld()
        }
    }

    private fun runFlows(format: String) {
        val long: AudioSource = source(format, "long", 40)
        val other: AudioSource = source(format, "other", 40)
        val loop: AudioSource = source(format, "loop", 6)
        val player: AudioPlayer = player()
        player.setPlaybackSpeed(SPEED)

        for (trial in 0 until TRIALS) {
            assertIs<PlayerState.Ready>(player.prepareBlocking(if (trial % 2 == 0) long else other))
            player.play()
            record(format, "first play after prepare", trial, player.covered(), player)
        }

        assertIs<PlayerState.Ready>(player.prepareBlocking(long))
        player.play()
        for (trial in 0 until TRIALS) {
            player.pause()
            userRest(REST_MS)
            player.play()
            record(format, "pause and resume", trial, player.covered(), player)
        }
        for (trial in 0 until TRIALS) {
            player.seekTo(2_000L + trial * 3_000L)
            record(format, "seek while playing", trial, player.covered(), player)
        }
        for (trial in 0 until TRIALS) {
            player.stop()
            userRest(REST_MS)
            player.play()
            record(format, "stop then play", trial, player.covered(), player)
        }
        for (trial in 0 until TRIALS) {
            player.replay()
            record(format, "replay while playing", trial, player.covered(), player)
        }
        for (trial in 0 until TRIALS) {
            player.pause()
            player.setPlaybackSpeed(1f)
            player.setPlaybackSpeed(SPEED)
            userRest(REST_MS)
            player.play()
            record(format, "speed set while paused then play", trial, player.covered(), player)
        }

        assertIs<PlayerState.Ready>(player.prepareBlocking(loop))
        player.setRepeatMode(RepeatMode.One)
        player.play()
        for (trial in 0 until TRIALS) {
            awaitWrap(player)
            userRest(WRAP_SETTLE_MS)
            val before: Long = player.playbackPositionFlow.value
            userRest(WINDOW_MS)
            val covered: Long = player.playbackPositionFlow.value - before
            record(format, "after a loop wrap", trial, covered, player)
        }
        player.setRepeatMode(RepeatMode.Off)
        player.unload()

        println("ADV-RM1-SPEED $format failures ${failures.size}: $failures")
        assertTrue(failures.isEmpty(), "$format: the media did not play at the chosen speed: $failures")
    }

    private fun awaitWrap(player: AudioPlayer) = runBlocking {
        withTimeout(HANG_MS) {
            var previous: Long = player.playbackPositionFlow.value
            player.playbackPositionFlow.first { position: Long ->
                val wrapped: Boolean = position < previous - 1_000L
                previous = position
                wrapped
            }
        }
    }

    @Test
    fun `a long WAV plays at the chosen speed after every everyday flow`() = runFlows("wav")


    private companion object {
        const val TRIALS: Int = 3
        const val SPEED: Float = 2f
        const val REST_MS: Long = 300L
        const val SETTLE_MS: Long = 600L
        const val WRAP_SETTLE_MS: Long = 1_500L
        const val WINDOW_MS: Long = 1_000L
        const val MIN_COVERED_MS: Long = 1_500L
    }
}
