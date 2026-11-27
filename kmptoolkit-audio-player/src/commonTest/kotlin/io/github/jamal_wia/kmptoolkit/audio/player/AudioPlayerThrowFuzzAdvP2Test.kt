package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 2: a transport or settings call of the engine that throws BEFORE its effect (the platform refused) at a random
 * moment. `PlaybackEngine`: "If a method throws anyway, the player settles instead of wedging". After the call the state must
 * agree with what the engine was last told: Playing only over a started engine, Ready/Paused never over a started one, and a
 * Playing player polls.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerThrowFuzzAdvP2Test {

    private class Refusing(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var running: Boolean = false
        var armed: String? = null
        var thrown: Int = 0
        val log: MutableList<String> = mutableListOf()

        private fun gate(name: String) {
            log += name
            if (armed == name) {
                armed = null
                thrown++
                throw IllegalStateException("refused $name")
            }
        }

        override fun start() { gate("start"); running = true; inner.start() }
        override fun pause() { gate("pause"); running = false; inner.pause() }
        override fun seekTo(positionMs: Long) { gate("seekTo"); inner.seekTo(positionMs) }
        override fun setSpeed(speed: Float) { gate("setSpeed"); inner.setSpeed(speed) }
        override fun setVolume(volume: Float) { gate("setVolume"); inner.setVolume(volume) }
        override fun setLooping(looping: Boolean) { gate("setLooping"); inner.setLooping(looping) }
        override fun release() { running = false; inner.release() }
    }

    @Test
    fun `a refused engine call never leaves state and engine disagreeing`() {
        val methods: List<String> = listOf("start", "pause", "seekTo", "setSpeed", "setVolume", "setLooping")
        val failures: MutableSet<String> = linkedSetOf()
        val categories: MutableMap<String, Int> = linkedMapOf()
        var thrown = 0
        for (seed: Long in 1L..600L) {
            runTest {
                val random = Random(seed)
                val inner = RecordingPlaybackEngine(duration = 10_000L)
                val engine = Refusing(inner)
                val player: AudioPlayer = createAudioPlayer(
                    engine,
                    AudioPlayerConfig(positionUpdateIntervalMs = 100L, loadTimeout = Duration.INFINITE),
                    StandardTestDispatcher(testScheduler),
                )
                var seedFailed = false
                try {
                    player.prepare(AudioSource.Remote("https://example.test/a.mp3"))
                    repeat(40) { step: Int ->
                        if (seedFailed) return@repeat
                        val before: PlayerState = player.stateFlow.value
                        val armedWith: String? = if (random.nextInt(3) == 0) methods[random.nextInt(methods.size)] else null
                        engine.armed = armedWith
                        engine.log.clear()
                        val op: Int = random.nextInt(11)
                        val name: String = when (op) {
                            0, 1, 2 -> "play"
                            3 -> "pause"
                            4 -> "stop"
                            5 -> "seekTo"
                            6 -> "seekForward"
                            7 -> "replay"
                            8 -> "setRepeat"
                            9 -> "setVolume"
                            else -> "setSpeed"
                        }
                        try {
                            when (op) {
                                0, 1, 2 -> player.play()
                                3 -> player.pause()
                                4 -> player.stop()
                                5 -> player.seekTo(random.nextLong(0L, 10_000L))
                                6 -> player.seekForward(random.nextLong(0L, 3_000L))
                                7 -> player.replay()
                                8 -> player.setRepeatMode(RepeatMode.entries[random.nextInt(2)])
                                9 -> player.setVolume(random.nextFloat())
                                else -> player.setPlaybackSpeed(0.5f + random.nextFloat())
                            }
                        } catch (expected: IllegalStateException) {
                            thrown++
                        }
                        runCurrent()
                        val raised: Boolean = engine.armed == null && armedWith != null && armedWith in engine.log
                        engine.armed = null
                        val state: PlayerState = player.stateFlow.value
                        val label = "seed=$seed step=$step op=$name armed=$armedWith before=$before after=$state log=${engine.log}"
                        when (state) {
                            is PlayerState.Playing -> if (!engine.running) failures += "Playing over a paused engine: $label"
                            is PlayerState.Ready, is PlayerState.Paused -> if (engine.running) failures += "$state over a running engine: $label"
                            else -> Unit
                        }
                        if (failures.size > categories.values.sum()) {
                            seedFailed = true
                            val k = "op=$name armed=$armedWith state=${before::class.simpleName}->${state::class.simpleName} log=${engine.log}"
                            categories[k] = (categories[k] ?: 0) + 1
                        }
                        if (seedFailed) return@repeat
                        if (state is PlayerState.Playing && engine.running) {
                            val reads: Int = inner.positionReads
                            advanceTimeBy(250L)
                            runCurrent()
                            if (player.stateFlow.value is PlayerState.Playing && inner.positionReads == reads) failures += "Playing without a poll: $label"
                        }
                        if (state is PlayerState.Error) {
                            // recover for the walk
                            player.unload()
                            player.prepare(AudioSource.Remote("https://example.test/b$step.mp3"))
                        }
                        if (raised) Unit
                    }
                } finally {
                    player.release()
                }
            }
        }
        assertTrue(thrown > 100, "control: refusals must surface, saw $thrown")
        assertEquals(emptyMap(), categories, "first disagreement per seed, by category")
    }
}
