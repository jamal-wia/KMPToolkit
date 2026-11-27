package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.RepeatMode
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Adversarial round 6, unit B, character lifecycle-chaos: seeded random lifecycles of the real player over the bridge
 * over a scripted video engine: prepare, transport, speed (NaN, negative, huge), volume, repeat, unload, events from the
 * engine (live and stale forwarders), and a release that sometimes comes from inside an immediate collector.
 *
 * Sentences checked: PlaybackEngine.dispose "Called exactly once, from AudioPlayer.release(), after the last release
 * ...; nothing is called afterwards"; AudioPlayer "After release the state is Idle", "release is idempotent"; "Never call
 * the listener after release() returns" (as seen by the player: a late report changes nothing).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BridgePlayerChaosAdvB6Test {

    @Test
    fun `seeded lifecycles end released with one last dispose and a silent engine afterwards`() = runTest {
        var releasedFromCollector = 0
        var sawPlaying = 0
        for (seed in 1..SEEDS) {
            val video = ScriptedVideoEngine()
            val player: AudioPlayer = createAudioPlayer(
                engine = bridgeOver(video),
                config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
                coroutineContext = StandardTestDispatcher(testScheduler),
            )
            val random = Random(seed.toLong())
            val releaseInCollector: Boolean = random.nextBoolean()
            val trigger: Int = random.nextInt(3)
            val collector = launch(Dispatchers.Unconfined) {
                player.stateFlow.collect { state: PlayerState ->
                    val hit: Boolean = when (trigger) {
                        0 -> state is PlayerState.Completed
                        1 -> state is PlayerState.Error
                        else -> state is PlayerState.Paused
                    }
                    if (releaseInCollector && hit) {
                        releasedFromCollector++
                        player.release()
                    }
                }
            }
            val staleForwarders: MutableList<VideoPlaybackEngineListener> = mutableListOf()
            for (step in 0 until STEPS) {
                val op: Int = random.nextInt(14)
                try {
                    when (op) {
                        0, 1 -> player.prepare(AudioSource.Remote("https://example.test/$seed-$step.mp3"))
                        2 -> player.prepare(AudioSource.File("/tmp/none/$seed-$step.mp3"))
                        3 -> player.play()
                        4 -> player.pause()
                        5 -> player.seekTo(random.nextInt(20_000).toLong() - 5_000L)
                        6 -> player.setPlaybackSpeed(floatArrayOf(Float.NaN, -1f, 0f, 1.5f, 1e9f, -0f)[random.nextInt(6)])
                        7 -> player.setVolume(floatArrayOf(Float.NaN, -2f, 0.5f, 7f)[random.nextInt(4)])
                        8 -> player.setRepeatMode(RepeatMode.entries[random.nextInt(RepeatMode.entries.size)])
                        9 -> player.unload()
                        10 -> video.current?.also { staleForwarders += it }?.onCompleted()
                        11 -> video.current?.onBufferingChanged(random.nextBoolean())
                        12 -> video.current?.onFailed(IllegalStateException("engine broke at $seed/$step"))
                        else -> if (staleForwarders.isNotEmpty()) staleForwarders[random.nextInt(staleForwarders.size)].onCompleted()
                    }
                } catch (expected: Throwable) {
                    throw AssertionError("seed $seed step $step op $op: the player threw $expected", expected)
                }
                runCurrent()
                if (player.stateFlow.value is PlayerState.Playing) sawPlaying++
            }

            player.release()
            runCurrent()
            val callsAtRelease: Int = video.calls.size
            assertEquals(1, video.disposeCount.get(), "seed $seed: dispose count")
            assertEquals("dispose", video.calls.last(), "seed $seed: something was called after dispose: ${video.calls.takeLast(4)}")
            // Idle, or the documented Error of a prepare that came after an earlier release (AudioPlayer rule 4).
            val settled: PlayerState = player.stateFlow.value
            assertTrue(
                settled == PlayerState.Idle || (settled is PlayerState.Error && settled.cause is AudioPlayerReleasedException),
                "seed $seed: state after release was $settled",
            )
            // A late report from any forwarder and every transport call changes nothing and reaches nothing.
            staleForwarders.forEach { forwarder: VideoPlaybackEngineListener -> forwarder.onCompleted(); forwarder.onFailed(IllegalStateException("late")) }
            video.current?.onCompleted()
            player.play()
            player.seekTo(5L)
            player.setPlaybackSpeed(2f)
            player.release()
            runCurrent()
            assertEquals(settled, player.stateFlow.value, "seed $seed: a late call changed the released player")
            assertEquals(callsAtRelease, video.calls.size, "seed $seed: the released player reached the engine: ${video.calls.drop(callsAtRelease)}")
            assertEquals(1, video.disposeCount.get(), "seed $seed: dispose count after late calls")
            collector.cancel()
        }
        assertTrue(sawPlaying > SEEDS, "control: the walks reached Playing ($sawPlaying)")
        assertTrue(releasedFromCollector > 0, "control: some releases came from inside a collector ($releasedFromCollector)")
    }

    private companion object {
        const val SEEDS: Int = 120
        const val STEPS: Int = 40
    }
}
