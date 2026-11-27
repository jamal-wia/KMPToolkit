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
 * Unit P round 3, `concurrency-storm`: engine-side reports from foreign threads (the platform thread that outlives
 * `unload` and, against the engine contract, `release`) and setting writers on several threads.
 *
 * Contract sentences: `EngineAudioPlayer` "Both callbacks describe a loaded source. One arriving when nothing is loaded ...
 * is stale and must not resurrect state"; `AudioPlayer` lifecycle rule 5 "After release the state is Idle"; `setVolume` and
 * `setPlaybackSpeed` ignore NaN, clamp infinities, and `-0f` is stored as `0f`; the engine only ever receives volumes in
 * `0f..1f` and rates inside the player's range.
 */
class AudioPlayerReportsAndSettingsStormAdvP3Test {

    @Test
    fun `reports from two threads never move a player that was unloaded or released`() = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(120.seconds) {
                val engine = OracleEngine()
                engine.plan = { OracleEngine.LoadPlan(0L) }
                val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(positionUpdateIntervalMs = 1L), Dispatchers.Default)
                val stateChanges: MutableStateFlow<Int> = MutableStateFlow(0)
                val positionChanges: MutableStateFlow<Int> = MutableStateFlow(0)
                val bufferingChanges: MutableStateFlow<Int> = MutableStateFlow(0)
                val collectors: List<Job> = listOf(
                    launch(Dispatchers.Unconfined) { player.stateFlow.collect { stateChanges.update { it + 1 } } },
                    launch(Dispatchers.Unconfined) { player.playbackPositionFlow.collect { positionChanges.update { it + 1 } } },
                    launch(Dispatchers.Unconfined) { player.isBufferingFlow.collect { bufferingChanges.update { it + 1 } } },
                )
                val stop: MutableStateFlow<Boolean> = MutableStateFlow(false)
                val delivered: MutableStateFlow<Long> = MutableStateFlow(0L)
                val reporters: List<Job> = List(2) { id: Int ->
                    launch(Dispatchers.Default) {
                        val random = Random(20_261_129L + id)
                        while (!stop.value) {
                            when (random.nextInt(4)) {
                                0 -> engine.reportCompleted()
                                1 -> engine.reportFailed(IllegalStateException("late $id"))
                                2 -> engine.reportBuffering(true)
                                else -> engine.reportBuffering(false)
                            }
                            delivered.update { it + 1L }
                            yield()
                        }
                    }
                }
                suspend fun letReportsLand() {
                    val target: Long = delivered.value + 300L
                    while (delivered.value < target) yield()
                }
                for (round in 0 until 40) {
                    player.prepare(AudioSource.File("/m/quick-$round.mp3"))
                    player.play()
                    player.unload()
                    repeat(3) { player.setMuted(false) }
                    // Reports that were stamped before the unload are drained now; from here on the player has no source.
                    val states: Int = stateChanges.value
                    val positions: Int = positionChanges.value
                    val bufferings: Int = bufferingChanges.value
                    letReportsLand()
                    val label = "round $round state=${player.stateFlow.value}"
                    assertEquals(PlayerState.Idle, player.stateFlow.value, "reports resurrected an unloaded player; $label")
                    assertEquals(states, stateChanges.value, "state emitted after unload; $label")
                    assertEquals(positions, positionChanges.value, "position emitted after unload; $label")
                    assertEquals(bufferings, bufferingChanges.value, "buffering emitted after unload; $label")
                    assertEquals(0L, player.playbackPositionFlow.value, "playhead moved after unload; $label")
                    assertTrue(!player.isBufferingFlow.value, "buffering after unload; $label")
                    assertEquals(emptyList(), engine.violations.value, "a stale report reached the engine; $label")
                }
                player.prepare(AudioSource.File("/m/quick-last.mp3"))
                player.play()
                player.release()
                repeat(3) { player.setMuted(false) }
                val states: Int = stateChanges.value
                val positions: Int = positionChanges.value
                val bufferings: Int = bufferingChanges.value
                letReportsLand()
                val label = "after release state=${player.stateFlow.value}"
                assertEquals(PlayerState.Idle, player.stateFlow.value, "reports moved a released player; $label")
                assertEquals(states, stateChanges.value, "state emitted after release; $label")
                assertEquals(positions, positionChanges.value, "position emitted after release; $label")
                assertEquals(bufferings, bufferingChanges.value, "buffering emitted after release; $label")
                assertEquals(1, engine.disposeCount.value, "dispose exactly once; $label")
                assertEquals(emptyList(), engine.violations.value, "a stale report reached a disposed engine; $label")
                stop.value = true
                reporters.joinAll()
                collectors.forEach { it.cancel() }
                assertTrue(delivered.value > 12_000L, "control: reports were delivered, saw ${delivered.value}")
                assertTrue(stateChanges.value > 80, "control: the state really changed, saw ${stateChanges.value}")
            }
        }
    }

    @Test
    fun `setting writers on six threads with NaN negative zero and infinities never publish or push an invalid value`() = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(120.seconds) {
                val seed = 20_261_130L
                val engine = OracleEngine()
                engine.plan = { OracleEngine.LoadPlan(0L) }
                val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(positionUpdateIntervalMs = 1L), Dispatchers.Default)
                val bad: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
                val emissions: MutableStateFlow<Int> = MutableStateFlow(0)
                val range: ClosedFloatingPointRange<Float> = player.playbackSpeedRange
                val collectors: List<Job> = listOf(
                    launch(Dispatchers.Unconfined) {
                        player.volumeFlow.collect { v: Float ->
                            emissions.update { it + 1 }
                            if (v.isNaN() || v < 0f || v > 1f || v.toRawBits() == (-0f).toRawBits()) bad.update { it + "volume $v" }
                        }
                    },
                    launch(Dispatchers.Unconfined) {
                        player.playbackSpeedFlow.collect { s: Float ->
                            emissions.update { it + 1 }
                            if (s.isNaN() || s < range.start || s > range.endInclusive) bad.update { it + "speed $s" }
                        }
                    },
                )
                val values: List<Float> = listOf(Float.NaN, -0f, 0f, 1e-30f, 0.3f, 0.99f, 1f, 1.0001f, 2.5f, 100f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -3f)
                player.prepare(AudioSource.File("/m/quick-settings.mp3"))
                player.play()
                val writers: List<Job> = List(6) { id: Int ->
                    launch(Dispatchers.Default) {
                        val random = Random(seed + id)
                        repeat(2_000) { index: Int ->
                            when (random.nextInt(8)) {
                                0, 1 -> player.setVolume(values[random.nextInt(values.size)])
                                2, 3 -> player.setPlaybackSpeed(values[random.nextInt(values.size)])
                                4 -> player.setMuted(random.nextBoolean())
                                5 -> player.setRepeatMode(RepeatMode.entries[random.nextInt(2)])
                                6 -> if (id == 0 && index % 40 == 0) player.pause() else player.play()
                                else -> if (id == 1 && index % 150 == 0) player.unload() else if (id == 1 && index % 150 == 1) player.prepare(AudioSource.File("/m/quick-again-$index.mp3")) else yield()
                            }
                        }
                    }
                }
                writers.joinAll()
                while (engine.loadsInFlight.value > 0) yield()
                repeat(2) { player.setMuted(player.isMutedFlow.value) }
                collectors.forEach { it.cancel() }
                val state: PlayerState = player.stateFlow.value
                val full = "seed $seed state=$state volume=${player.volumeFlow.value} muted=${player.isMutedFlow.value} speed=${player.playbackSpeedFlow.value}"
                assertEquals(emptyList(), bad.value, "an invalid value was published; $full")
                assertEquals(emptyList(), engine.violations.value, "an invalid value reached the engine; $full")
                if (state.isPlayable) {
                    val effective: Float = if (player.isMutedFlow.value) 0f else player.volumeFlow.value
                    assertEquals(effective, engine.appliedVolume.value, "engine volume; $full")
                    assertEquals(player.repeatModeFlow.value == RepeatMode.One, engine.appliedLooping.value, "engine looping; $full")
                }
                if (state is PlayerState.Playing) assertEquals(player.playbackSpeedFlow.value, engine.appliedSpeed.value, "engine speed; $full")
                assertTrue(emissions.value > 100, "control: the flows changed, saw ${emissions.value}")
                player.release()
                assertEquals(1, engine.disposeCount.value, "dispose exactly once; $full")
            }
        }
    }

    @Test
    fun `a stall is never published over Completed or without a source whatever thread reports it`() = runTest {
        val seed = 20_261_134L
        withContext(Dispatchers.Default) {
            withTimeout(120.seconds) {
                val engine = OracleEngine()
                engine.plan = { OracleEngine.LoadPlan(0L) }
                val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(positionUpdateIntervalMs = 1L), Dispatchers.Default)
                val bad: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
                val completedSeen: MutableStateFlow<Int> = MutableStateFlow(0)
                val stallsSeen: MutableStateFlow<Int> = MutableStateFlow(0)
                // Unconfined collectors run inside the write that woke them, on the writer's thread and under the player's
                // lock, so each sees a consistent pair of flows.
                val collectors: List<Job> = listOf(
                    launch(Dispatchers.Unconfined) {
                        player.isBufferingFlow.collect { buffering: Boolean ->
                            if (!buffering) return@collect
                            stallsSeen.update { it + 1 }
                            val state: PlayerState = player.stateFlow.value
                            // Preparing is allowed: "A stall reported while the source is still loading is published when the load
                            // settles", an instant before Ready.
                            if ((!state.isPlayable && state !is PlayerState.Preparing) || state is PlayerState.Completed) bad.update { it + "buffering published over $state" }
                        }
                    },
                    launch(Dispatchers.Unconfined) {
                        player.stateFlow.collect { state: PlayerState ->
                            if (state is PlayerState.Completed) completedSeen.update { it + 1 }
                            val stalled: Boolean = player.isBufferingFlow.value
                            if (stalled && (state is PlayerState.Completed || state is PlayerState.Idle || state is PlayerState.Error)) {
                                bad.update { it + "$state published while buffering" }
                            }
                        }
                    },
                )
                val stop: MutableStateFlow<Boolean> = MutableStateFlow(false)
                val reporters: List<Job> = List(2) { id: Int ->
                    launch(Dispatchers.Default) {
                        val random = Random(seed + id)
                        while (!stop.value) {
                            when (random.nextInt(6)) {
                                0 -> engine.reportCompleted()
                                in 1..3 -> engine.reportBuffering(true)
                                else -> engine.reportBuffering(false)
                            }
                            yield()
                        }
                    }
                }
                player.prepare(AudioSource.File("/m/quick-stall.mp3"))
                val drivers: List<Job> = List(4) { id: Int ->
                    launch(Dispatchers.Default) {
                        val random = Random(seed * 3 + id)
                        repeat(600) { index: Int ->
                            when (random.nextInt(10)) {
                                0, 1, 2 -> player.play()
                                3 -> player.pause()
                                4 -> player.seekTo(random.nextLong(0L, 10_001L))
                                5 -> player.stop()
                                6 -> player.replay()
                                7 -> if (index % 25 == 0) player.unload() else player.play()
                                8 -> if (index % 25 == 1) player.prepare(AudioSource.File("/m/quick-$index.mp3")) else player.pause()
                                else -> yield()
                            }
                            delay(random.nextLong(0L, 2L))
                        }
                    }
                }
                drivers.joinAll()
                stop.value = true
                reporters.joinAll()
                collectors.forEach { it.cancel() }
                assertEquals(emptyList(), bad.value, "seed $seed")
                assertEquals(emptyList(), engine.violations.value, "seed $seed")
                assertTrue(stallsSeen.value > 50, "control: stalls were published, saw ${stallsSeen.value}")
                assertTrue(completedSeen.value > 10, "control: the end was reached, saw ${completedSeen.value}")
                player.release()
            }
        }
    }
}
