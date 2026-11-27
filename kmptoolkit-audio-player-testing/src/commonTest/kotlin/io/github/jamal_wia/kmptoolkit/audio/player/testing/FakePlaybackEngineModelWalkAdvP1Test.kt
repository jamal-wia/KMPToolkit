package io.github.jamal_wia.kmptoolkit.audio.player.testing

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.RepeatMode
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.isPlayable
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 1, own attack: the fake's own model of itself (`isPlaying`, `appliedVolume`, `isLooping`, `appliedSpeed`) is the
 * oracle in a seeded random walk driven through the real player, the way a consumer's test uses it. `FakePlaybackEngine` KDoc:
 * "the same state machine that ships to production": whatever the walk does, `Playing` is exactly the fake playing, `Ready` and
 * `Paused` never are, and the settings the player holds are the settings the fake was told. Seed in every message.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FakePlaybackEngineModelWalkAdvP1Test {

    @Test
    fun `random walks keep the player and the fake in agreement`() {
        val floats: List<Float> = listOf(Float.NaN, -0f, 0f, 0.3f, 1f, 1.7f, -2f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)
        var completions = 0
        var playingSteps = 0
        for (seed: Long in 1L..150L) {
            runTest {
                val random = Random(seed)
                val engine = FakePlaybackEngine(durationMs = if (seed % 6 == 0L) 0L else 8_000L)
                val player: AudioPlayer = createAudioPlayer(
                    engine,
                    AudioPlayerConfig(positionUpdateIntervalMs = 100L),
                    StandardTestDispatcher(testScheduler),
                )
                val trace: MutableList<String> = mutableListOf()
                try {
                    repeat(60) { step: Int ->
                        val name: String = when (random.nextInt(20)) {
                            0 -> { player.prepare(AudioSource.Remote("https://example.test/$step.mp3")); "prepare" }
                            1 -> { engine.loadFailure = IllegalStateException("load $step"); player.prepare(AudioSource.File("/m/$step.mp3")); engine.loadFailure = null; "prepareFail" }
                            2, 3 -> { player.play(); "play" }
                            4 -> { player.pause(); "pause" }
                            5 -> { player.stop(); "stop" }
                            6 -> { player.seekTo(random.nextLong(-100L, 10_000L)); "seek" }
                            7 -> { player.seekForward(random.nextLong(-5_000L, 20_000L)); "fwd" }
                            8 -> { player.seekBackward(random.nextLong(-5_000L, 20_000L)); "back" }
                            9 -> { player.replay(); "replay" }
                            10 -> { player.setPlaybackSpeed(floats[random.nextInt(floats.size)]); "speed" }
                            11 -> { player.setVolume(floats[random.nextInt(floats.size)]); "volume" }
                            12 -> { player.setMuted(random.nextBoolean()); "mute" }
                            13 -> { player.setRepeatMode(RepeatMode.entries[random.nextInt(2)]); "repeat" }
                            14 -> { player.unload(); "unload" }
                            15 -> { if (player.stateFlow.value is PlayerState.Playing) { engine.advancePositionBy(random.nextLong(0L, 9_000L)) }; engine.completePlayback(); "complete" }
                            16 -> { engine.failPlayback(IllegalStateException("late failure")); "fail" }
                            17 -> { engine.setBuffering(random.nextBoolean()); "buffering" }
                            18 -> { engine.advancePositionBy(random.nextLong(0L, 3_000L)); "advance" }
                            else -> { advanceTimeBy(random.nextLong(1L, 400L)); runCurrent(); "tick" }
                        }
                        trace += name
                        val state: PlayerState = player.stateFlow.value
                        val label = "seed=$seed step=$step after $name; trace=${trace.takeLast(8)}; state=$state"
                        when (state) {
                            is PlayerState.Playing -> { playingSteps++; assertEquals(true, engine.isPlaying, "$label: Playing, fake not playing") }
                            is PlayerState.Ready, is PlayerState.Paused -> assertEquals(false, engine.isPlaying, "$label: fake playing under $state")
                            is PlayerState.Completed -> { completions++; assertEquals(false, engine.isPlaying, "$label: fake playing after the end") }
                            else -> Unit
                        }
                        if (state.isPlayable) {
                            assertEquals(player.repeatModeFlow.value == RepeatMode.One, engine.isLooping, "$label: looping")
                            val effective: Float = if (player.isMutedFlow.value) 0f else player.volumeFlow.value
                            assertEquals(effective, engine.appliedVolume, "$label: volume")
                        }
                        if (state is PlayerState.Playing) assertEquals(player.playbackSpeedFlow.value, engine.appliedSpeed, "$label: speed")
                        assertTrue(state !is PlayerState.Preparing, "$label: Preparing after an instant load")
                    }
                } finally {
                    player.release()
                }
                assertEquals(1, engine.disposeCount, "seed=$seed: dispose count")
                assertEquals(false, engine.hasListener, "seed=$seed: listener still attached")
            }
        }
        assertTrue(completions > 30 && playingSteps > 300, "control: the walk must complete and play often, saw completions=$completions playing=$playingSteps")
    }
}
