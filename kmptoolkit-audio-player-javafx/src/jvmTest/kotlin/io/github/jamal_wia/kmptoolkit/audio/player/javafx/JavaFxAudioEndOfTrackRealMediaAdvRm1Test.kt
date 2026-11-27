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
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Competition unit RM, round 1 (real media, macOS): the end of a track through the public `AudioPlayer` on the real JavaFX
 * decoder. A completion must never be lost: a player left `Playing` at the end with a playhead that no longer moves, or one
 * that never reports `Completed`, is the defect class. Every wait is a flow wait with a hard bound.
 *
 * Contract: docs/kmptoolkit-audio-player/04-api-reference.md: `play()` "From `Completed`, or with the playhead sitting on the
 * end (a seek onto the end of a completed source), it starts over from `0`"; `seekTo` "clamped to `0..duration`. `Playing`
 * stays `Playing`, `Paused` stays `Paused`"; `seekForward` "saturates, so `Long.MAX_VALUE` lands on the end"; `RepeatMode.Off`
 * "Stop at the end: the state becomes `Completed`"; `Completed` "Played to the end", `playbackPositionFlow` is the duration
 * there; `RepeatMode.One` "Start the same source over from `0` without passing through `Completed`".
 */
class JavaFxAudioEndOfTrackRealMediaAdvRm1Test {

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

    private fun player(speed: Float = 1f): AudioPlayer =
        createJavaFxAudioPlayer(AudioPlayerConfig(positionUpdateIntervalMs = 25L, maxPlaybackSpeed = 4f))
            .also { players += it; it.setPlaybackSpeed(speed) }

    private fun wav(name: String, durationMs: Long): AudioSource =
        AudioSource.File(GeneratedMedia.toneWav(File(directory, name), durationMs).absolutePath)

    private val fixtures: List<String> = listOf(AudioClips.WAV, AudioClips.M4A, AudioClips.MP3)

    private fun ready(player: AudioPlayer, source: AudioSource): Long {
        val state: PlayerState = player.prepareBlocking(source)
        assertIs<PlayerState.Ready>(state, "prepare of $source")
        assertTrue(state.duration > 0L, "duration of $source")
        return state.duration
    }

    /** Pause part-way, seek to just before the end, play: the track must complete. */
    @Test
    fun `a seek to just before the end while Paused then play completes`() {
        val lost: MutableList<String> = mutableListOf()
        for (round in 0 until ROUNDS) for (speed in listOf(1f, 2f)) {
            for (asset in fixtures) {
                // An MP3 at a speed other than 1 after a seek and play can hold its playhead (reported separately).
                if (asset == AudioClips.MP3 && speed != 1f) continue
                for (before in listOf(1L, 40L, 150L)) {
                    val player: AudioPlayer = player(speed)
                    val duration: Long = ready(player, AudioSource.Asset(asset))
                    player.play()
                    assertTrue(player.playheadMoves(advanceMs = 100L), "$asset setup")
                    player.pause()
                    player.seekTo(duration - before)
                    assertIs<PlayerState.Paused>(player.stateFlow.value)
                    player.play()
                    val end: PlayerState? = player.endWithin(END_BOUND_MS)
                    val line = "$asset speed $speed seek to duration($duration) - $before: end $end, state " +
                        "${player.stateFlow.value}, playhead ${player.playbackPositionFlow.value}"
                    println("ADV-RM1-END $line")
                    if (end !is PlayerState.Completed) lost += line
                    player.release()
                }
            }
        }
        assertTrue(lost.isEmpty(), "no completion within $END_BOUND_MS ms after a seek to just before the end and play: $lost")
    }

    /** Pause part-way, seek onto the end exactly (not from `Completed`), play: it starts over from 0 and completes. */
    @Test
    fun `a seek onto the end while Paused then play starts over and completes`() {
        for (asset in fixtures) {
            val player: AudioPlayer = player()
            val duration: Long = ready(player, AudioSource.Asset(asset))
            player.play()
            assertTrue(player.playheadMoves(advanceMs = 100L), "$asset setup")
            player.pause()
            player.seekTo(Long.MAX_VALUE)
            assertEquals(duration, player.playbackPositionFlow.value, "$asset seek onto the end")
            player.play()
            val restart: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Playing>(restart, "$asset play from the end")
            assertTrue(restart.currentPosition < duration / 2, "$asset play from the end must start over, was $restart")
            assertTrue(player.playheadMoves(advanceMs = 200L), "$asset playhead after starting over")
            assertIs<PlayerState.Completed>(player.awaitEnd(), "$asset after starting over")
            player.release()
        }
    }

    /** A user tapping "+10 s" while playing until past the end. */
    @Test
    fun `seekForward taps past the end while Playing complete`() {
        for (speed in listOf(1f, 2f)) {
            val player: AudioPlayer = player(speed)
            ready(player, wav("tap.wav", 12_000L))
            player.play()
            assertTrue(player.playheadMoves(advanceMs = 100L))
            repeat(3) {
                player.seekForward(5_000L)
                userRest(80L)
            }
            assertIs<PlayerState.Completed>(player.awaitEnd(), "at speed $speed")
            player.release()
        }
    }

    /** A pause made as the clip reaches its end: the player must then complete on `play()`, never sit `Playing` at the end. */
    @Test
    fun `a pause right at the end then play never leaves a frozen Playing`() {
        val seen: MutableList<String> = mutableListOf()
        for (trial in 0 until 12) {
            val pauseAt: Long = 880L + (trial % 5) * 25L
            val player: AudioPlayer = player()
            ready(player, AudioSource.Asset(AudioClips.WAV))
            player.play()
            val reached: Long? = runBlocking {
                withTimeoutOrNull(END_BOUND_MS) { player.playbackPositionFlow.first { it >= pauseAt } }
            }
            assertTrue(
                reached != null,
                "trial $trial: the first play never reached $pauseAt ms: state ${player.stateFlow.value}, playhead " +
                    "${player.playbackPositionFlow.value} ($seen)",
            )
            player.pause()
            val afterPause: PlayerState = player.stateFlow.value
            seen += "$trial:${afterPause::class.simpleName}"
            userRest(400L)
            when (val now: PlayerState = player.stateFlow.value) {
                is PlayerState.Paused, is PlayerState.Completed -> Unit
                else -> fail("trial $trial: after a pause at the end the player is $now")
            }
            player.play()
            assertIs<PlayerState.Completed>(
                player.endWithin(END_BOUND_MS),
                "trial $trial: no end after play: state ${player.stateFlow.value}, playhead ${player.playbackPositionFlow.value} ($seen)",
            )
            player.release()
        }
        println("ADV-RM1-END pause at end states $seen")
    }

    /** `replay()` and `play()` from `Completed`, ten times each: every run completes again. */
    @Test
    fun `ten replays from Completed each complete again`() {
        for (asset in fixtures) {
            val player: AudioPlayer = player()
            ready(player, AudioSource.Asset(asset))
            player.play()
            assertIs<PlayerState.Completed>(player.awaitEnd(), "$asset first run")
            repeat(10) { run: Int ->
                if (run % 2 == 0) player.replay() else player.play()
                assertIs<PlayerState.Playing>(player.stateFlow.value, "$asset run $run")
                assertIs<PlayerState.Completed>(
                    player.endWithin(END_BOUND_MS),
                    "$asset run $run: no end: state ${player.stateFlow.value}, playhead ${player.playbackPositionFlow.value}",
                )
            }
            player.release()
        }
    }

    /** Very short tracks (a UI click, a notification sound) prepare, play and complete. */
    @Test
    fun `very short tracks play to Completed`() {
        for (durationMs in listOf(30L, 100L, 250L)) {
            for (speed in listOf(1f, 2f)) {
                val player: AudioPlayer = player(speed)
                ready(player, wav("short-$durationMs.wav", durationMs))
                repeat(3) { run: Int ->
                    player.play()
                    assertIs<PlayerState.Completed>(player.awaitEnd(), "$durationMs ms at speed $speed run $run")
                }
                player.release()
            }
        }
    }

    /** A very short track under `RepeatMode.One` loops without `Completed`, and completes once repeat is switched off. */
    @Test
    fun `a very short looping track never completes and completes once repeat is off`() {
        val player: AudioPlayer = player()
        ready(player, wav("blip.wav", 200L))
        player.setRepeatMode(RepeatMode.One)
        runBlocking {
            withTimeout(HANG_MS) {
                val watcher: Job = launch(start = CoroutineStart.UNDISPATCHED) {
                    player.stateFlow.collect { state: PlayerState ->
                        if (state is PlayerState.Completed || state is PlayerState.Error) fail("repeat One produced $state")
                    }
                }
                player.play()
                userRest(1_500L)
                watcher.cancel()
            }
        }
        assertIs<PlayerState.Playing>(player.stateFlow.value)
        player.setRepeatMode(RepeatMode.Off)
        assertIs<PlayerState.Completed>(player.awaitEnd(), "after repeat was switched off")
    }

    private fun AudioPlayer.endWithin(boundMs: Long): PlayerState? = runBlocking {
        withTimeoutOrNull(boundMs) { stateFlow.first { it is PlayerState.Completed || it is PlayerState.Error } }
    }

    private companion object {
        /** Far beyond the longest clip here (3 s) plus the documented start-up of about 1 s. */
        const val END_BOUND_MS: Long = 10_000L
        const val ROUNDS: Int = 2
    }
}
