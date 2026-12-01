package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Unit P round 3, `concurrency-storm`: what a collector sees while many threads work.
 *
 * Contract sentences: `EngineAudioPlayer` "none [of the transitions] can interleave with another" and `AudioPlayer` threading
 * "none of them can overwrite a state another one just wrote" (the position a collector sees never goes backwards while
 * nothing moves the playhead back); `AudioPlayer.setRepeatMode` "Under [RepeatMode.One] the state never becomes
 * [PlayerState.Completed]" (also while the engine reports its end from other threads, which an engine that loops does not
 * do, so the player's answer to a stray report is what is tested).
 */
class AudioPlayerOrderAndRepeatStormAdvP3Test {

    @Test
    fun `positions a collector sees never go backwards while four threads play pause and change settings`() = runTest {
        val seed = 20_261_131L
        withContext(Dispatchers.Default) {
            withTimeout(120.seconds) {
                val engine = OracleEngine(duration = 10_000_000L)
                engine.plan = { OracleEngine.LoadPlan(0L) }
                val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(positionUpdateIntervalMs = 1L), Dispatchers.Default)
                val problems: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
                val lastPosition: MutableStateFlow<Long> = MutableStateFlow(0L)
                val lastStatePosition: MutableStateFlow<Long> = MutableStateFlow(0L)
                val positionEmissions: MutableStateFlow<Int> = MutableStateFlow(0)
                val collectors: List<Job> = listOf(
                    launch(Dispatchers.Unconfined) {
                        player.playbackPositionFlow.collect { p: Long ->
                            positionEmissions.update { it + 1 }
                            if (p < lastPosition.value) problems.update { it + "position flow went back ${lastPosition.value} -> $p" }
                            lastPosition.value = p
                        }
                    },
                    launch(Dispatchers.Unconfined) {
                        player.stateFlow.collect { state: PlayerState ->
                            val p: Long = when (state) {
                                is PlayerState.Playing -> state.currentPosition
                                is PlayerState.Paused -> state.currentPosition
                                else -> return@collect
                            }
                            if (p < lastStatePosition.value) problems.update { it + "state position went back ${lastStatePosition.value} -> $p in $state" }
                            lastStatePosition.value = p
                        }
                    },
                )
                player.prepare(AudioSource.File("/m/quick-order.mp3"))
                val drivers: List<Job> = List(4) { id: Int ->
                    launch(Dispatchers.Default) {
                        val random = Random(seed + id)
                        repeat(1_500) {
                            when (random.nextInt(8)) {
                                0, 1, 2 -> player.play()
                                3, 4 -> player.pause()
                                5 -> player.setPlaybackSpeed(0.5f + random.nextFloat())
                                6 -> player.setVolume(random.nextFloat())
                                else -> player.setMuted(random.nextBoolean())
                            }
                            if (it % 7 == 0) yield()
                        }
                    }
                }
                drivers.joinAll()
                repeat(2) { player.setMuted(player.isMutedFlow.value) }
                collectors.forEach { it.cancel() }
                assertEquals(emptyList(), problems.value, "seed $seed")
                assertEquals(emptyList(), engine.violations.value, "seed $seed")
                assertTrue(positionEmissions.value > 50, "control: the playhead moved and was published, saw ${positionEmissions.value}")
                player.release()
            }
        }
    }

    @Test
    fun `under repeat one no thread ever sees Completed whatever the engine reports and the callers do`() = runTest {
        val seed = 20_261_132L
        withContext(Dispatchers.Default) {
            withTimeout(120.seconds) {
                val engine = OracleEngine()
                engine.plan = { OracleEngine.LoadPlan(0L) }
                val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(positionUpdateIntervalMs = 1L), Dispatchers.Default)
                val completedSeen: MutableStateFlow<Int> = MutableStateFlow(0)
                val playingSeen: MutableStateFlow<Int> = MutableStateFlow(0)
                val collector: Job = launch(Dispatchers.Unconfined) {
                    player.stateFlow.collect { state: PlayerState ->
                        if (state is PlayerState.Completed) completedSeen.update { it + 1 }
                        if (state is PlayerState.Playing) playingSeen.update { it + 1 }
                    }
                }
                val stop: MutableStateFlow<Boolean> = MutableStateFlow(false)
                val delivered: MutableStateFlow<Long> = MutableStateFlow(0L)
                val reporters: List<Job> = List(2) { id: Int ->
                    launch(Dispatchers.Default) {
                        while (!stop.value) {
                            engine.reportCompleted()
                            delivered.update { it + 1L }
                            // Paced like a platform: an unpaced flood from two threads made this test take over a minute on iOS.
                            delay(1L)
                        }
                    }
                }
                suspend fun storm(phase: Int) {
                    List(4) { id: Int ->
                        launch(Dispatchers.Default) {
                            val random = Random(seed + phase * 10 + id)
                            repeat(400) {
                                when (random.nextInt(12)) {
                                    0, 1, 2 -> player.play()
                                    3 -> player.pause()
                                    4, 5 -> player.seekTo(random.nextLong(9_000L, 10_001L))
                                    6 -> player.stop()
                                    7 -> player.replay()
                                    8 -> player.seekForward(random.nextLong(0L, 3_000L))
                                    9 -> if (it % 50 == 0) player.prepare(AudioSource.File("/m/quick-${random.nextInt(100)}.mp3")) else player.play()
                                    10 -> if (it % 80 == 0) player.unload() else player.pause()
                                    else -> yield()
                                }
                                delay(random.nextLong(0L, 2L))
                            }
                        }
                    }.joinAll()
                }
                player.setRepeatMode(RepeatMode.One)
                player.prepare(AudioSource.File("/m/quick-first.mp3"))
                storm(1)
                // The mode was One from before the first source and never changed: no Completed may appear at all.
                repeat(2) { player.setMuted(player.isMutedFlow.value) }
                val label = "seed $seed state=${player.stateFlow.value} completedSeen=${completedSeen.value}"
                assertEquals(0, completedSeen.value, "Completed was published under repeat one; $label")
                assertEquals(emptyList(), engine.violations.value, label)
                assertTrue(playingSeen.value > 5, "control: the player played, saw ${playingSeen.value}")
                assertTrue(delivered.value > 100L, "control: completions were reported, saw ${delivered.value}")
                stop.value = true
                reporters.joinAll()
                collector.cancel()
                player.release()
            }
        }
    }
}
