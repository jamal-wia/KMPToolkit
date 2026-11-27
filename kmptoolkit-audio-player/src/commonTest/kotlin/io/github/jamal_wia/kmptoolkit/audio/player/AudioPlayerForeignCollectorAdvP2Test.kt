package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Unit P round 2, `lifecycle-chaos`: collectors that live on ANOTHER dispatcher (`Dispatchers.Default`, real threads) and
 * answer every flow change with a player call, while three more threads drive the player too. `AudioPlayer` threading:
 * "Every transition is serialized inside the player ... so none of them can overwrite a state another one just wrote."
 * Nothing here may deadlock (every wait has a real-time bound) and, once the collectors have been told to stop reacting and
 * the in-flight reactions have finished, the state, the position flow and the engine must agree.
 */
class AudioPlayerForeignCollectorAdvP2Test {

    private class SoundEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        /** Written under the player's lock, read by the test after everything has finished: an atomic cell. */
        val running: MutableStateFlow<Boolean> = MutableStateFlow(false)

        override fun start() {
            running.value = true
            inner.start()
        }

        override fun pause() {
            running.value = false
            inner.pause()
        }

        override fun release() {
            running.value = false
            inner.release()
        }
    }

    @Test
    fun `collectors on other threads calling the player leave state and engine in agreement`() = runTest {
        val seed = 20_261_127L
        val floats: List<Float> = listOf(Float.NaN, -0f, 0f, 0.3f, 1f, 1.7f, 9f)
        withContext(Dispatchers.Default) {
            withTimeout(90.seconds) {
                val inner = RecordingPlaybackEngine(duration = 10_000L)
                val engine = SoundEngine(inner)
                val player: AudioPlayer = createAudioPlayer(
                    engine,
                    AudioPlayerConfig(positionUpdateIntervalMs = 2L),
                    Dispatchers.Default,
                )
                val reacting: MutableStateFlow<Boolean> = MutableStateFlow(true)
                val inFlight: MutableStateFlow<Int> = MutableStateFlow(0)
                val reactions: MutableStateFlow<Int> = MutableStateFlow(0)
                val prepared: MutableStateFlow<Int> = MutableStateFlow(0)

                suspend fun act(random: Random) {
                    when (random.nextInt(16)) {
                        0, 1 -> player.play()
                        2 -> player.pause()
                        3 -> player.stop()
                        4 -> player.seekTo(random.nextLong(0L, 11_000L))
                        5 -> player.seekForward(random.nextLong(0L, 4_000L))
                        6 -> player.replay()
                        7 -> player.setPlaybackSpeed(floats[random.nextInt(floats.size)])
                        8 -> player.setVolume(floats[random.nextInt(floats.size)])
                        9 -> player.setMuted(random.nextBoolean())
                        10 -> player.setRepeatMode(RepeatMode.entries[random.nextInt(2)])
                        11 -> player.unload()
                        12, 13 -> { prepared.update { it + 1 }; player.prepare(AudioSource.File("/m/${random.nextInt(1000)}.mp3")) }
                        else -> player.seekBackward(random.nextLong(0L, 3_000L))
                    }
                }

                val collectors: MutableList<Job> = mutableListOf()
                fun <T> watch(id: Int, flow: Flow<T>) {
                    collectors += launch(Dispatchers.Default) {
                        val random = Random(seed + id)
                        flow.collect {
                            inFlight.update { it + 1 }
                            try {
                                if (reacting.value && random.nextInt(100) < 30) {
                                    reactions.update { it + 1 }
                                    act(random)
                                }
                            } finally {
                                inFlight.update { it - 1 }
                            }
                        }
                    }
                }
                watch(1, player.stateFlow)
                watch(2, player.playbackPositionFlow)
                watch(3, player.isBufferingFlow)
                watch(4, player.volumeFlow)
                watch(5, player.isMutedFlow)
                watch(6, player.repeatModeFlow)
                watch(7, player.playbackSpeedFlow)

                val drivers: List<Job> = List(3) { id: Int ->
                    launch(Dispatchers.Default) {
                        val random = Random(seed * 31 + id)
                        repeat(3_000) { act(random); yield() }
                    }
                }
                try {
                    player.prepare(AudioSource.File("/m/first.mp3"))
                    drivers.joinAll()
                    reacting.value = false
                    // In-flight reactions finish (each is bounded by the enclosing timeout); a hang here is a deadlock.
                    while (inFlight.value > 0) yield()
                    // One more settling pass for a reaction that began just before the flag flipped.
                    repeat(50) { yield() }
                    while (inFlight.value > 0) yield()

                    assertTrue(reactions.value > 500, "control: the collectors must react, saw ${reactions.value} (seed $seed)")
                    assertTrue(prepared.value > 200, "control: prepares must happen, saw ${prepared.value} (seed $seed)")
                    // A prepare may still be unwinding on another thread: wait for the engine to go quiet.
                    while (inner.activeLoads > 0) yield()
                    val state: PlayerState = player.stateFlow.value
                    val position: Long = player.playbackPositionFlow.value
                    val label = "seed $seed, state $state, position $position"
                    assertEquals(0, inner.releasesDuringLoad, "engine freed under a load; $label")
                    assertTrue(inner.maxConcurrentLoads <= 1, "overlapping loads; $label")
                    assertTrue(state !is PlayerState.Preparing, "stuck in Preparing; $label")
                    when (state) {
                        is PlayerState.Playing -> assertEquals(true, engine.running.value, "Playing over a stopped engine; $label")
                        is PlayerState.Ready, is PlayerState.Paused -> assertEquals(false, engine.running.value, "$state over a running engine; $label")
                        PlayerState.Idle -> assertEquals(0L, position, "Idle with a moved playhead; $label")
                        else -> Unit
                    }
                    if (state is PlayerState.Paused) {
                        assertEquals(state.currentPosition, position, "Paused position vs flow; $label")
                        assertEquals(state.currentPosition, inner.position, "Paused position vs engine; $label")
                    }
                    if (state.isPlayable) {
                        val effective: Float = if (player.isMutedFlow.value) 0f else player.volumeFlow.value
                        assertEquals(effective, inner.appliedVolume, "engine volume; $label")
                        assertEquals(player.repeatModeFlow.value == RepeatMode.One, inner.appliedLooping, "engine looping; $label")
                    }
                } finally {
                    reacting.value = false
                    player.release()
                    collectors.forEach { it.cancel() }
                }
                assertEquals(1, inner.disposeCount, "dispose exactly once (seed $seed)")
                val last: PlayerState = player.stateFlow.value
                assertTrue(
                    last == PlayerState.Idle || (last is PlayerState.Error && last.cause is AudioPlayerReleasedException),
                    "after release: $last (seed $seed)",
                )
            }
        }
    }
}
