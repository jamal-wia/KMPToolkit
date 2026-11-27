package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.FileNotFoundException
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * The real player over the bridge over a video engine that keeps the source it holds when a load fails or is
 * cancelled (it replaces it only when the new one is ready). PlaybackEngine.load: "discarding anything loaded before",
 * "must leave nothing playable behind" when it fails, "Cancelled, it leaves nothing loaded"; seen from the player: a
 * `Ready` source is the one that was prepared, and `Error` or `Idle` leaves the engine holding nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BridgePlayerStubbornEngineAdvB9Test {

    private enum class Next { Ready, Failure, OwnCancellation, Parked }

    private class Held(val url: String)

    private class KeepingVideo(private val scripted: ScriptedVideoEngine) : VideoPlaybackEngine by scripted {
        val held: MutableStateFlow<Held?> = MutableStateFlow(null)
        val next: MutableStateFlow<Next> = MutableStateFlow(Next.Ready)

        override suspend fun load(source: VideoSource) {
            when (next.value) {
                Next.Ready -> held.value = Held((source as VideoSource.Remote).url)
                Next.Failure -> throw FileNotFoundException("gone")
                Next.OwnCancellation -> throw CancellationException("the engine's own")
                Next.Parked -> awaitCancellation()
            }
        }

        override fun release() {
            held.value = null
            scripted.release()
        }
    }

    @Test
    fun `seeded prepares and teardowns keep the held source in step with the player state`() = runTest {
        var failures = 0
        var replacedWhileParked = 0
        for (seed in 1..SEEDS) {
            val video = KeepingVideo(ScriptedVideoEngine())
            val player: AudioPlayer = createAudioPlayer(
                engine = bridgeOver(video),
                config = AudioPlayerConfig(loadTimeout = TIMEOUT_MS.milliseconds),
                coroutineContext = StandardTestDispatcher(testScheduler),
            )
            val random = Random(seed.toLong())
            var parked: Job? = null
            var expected: String? = null
            for (step in 0 until STEPS) {
                val op: Int = random.nextInt(8)
                val url = "https://example.test/$seed-$step.mp3"
                val context = "seed $seed, step $step, op $op"
                if (parked?.isActive == true) replacedWhileParked++
                when (op) {
                    0, 1, 2 -> {
                        video.next.value = listOf(Next.Ready, Next.Failure, Next.OwnCancellation)[op]
                        launch { player.prepare(AudioSource.Remote(url)) }
                        runCurrent()
                        expected = if (op == 0) url else null
                    }
                    3 -> {
                        video.next.value = Next.Parked
                        parked = launch { player.prepare(AudioSource.Remote(url)) }
                        runCurrent()
                        expected = null
                    }
                    4 -> {
                        // A cancel of a prepare that is no longer parked changes nothing.
                        if (parked?.isActive == true) expected = null
                        parked?.cancel()
                        runCurrent()
                    }
                    5 -> {
                        advanceTimeBy(TIMEOUT_MS + 1L)
                        runCurrent()
                    }
                    6 -> {
                        launch { player.prepare(AudioSource.File(" ")) }
                        runCurrent()
                        expected = null
                    }
                    else -> {
                        player.unload()
                        runCurrent()
                        expected = null
                    }
                }
                val state: PlayerState = player.stateFlow.value
                if (state is PlayerState.Error) failures++
                if (expected != null) {
                    assertIs<PlayerState.Ready>(state, context)
                    assertEquals(expected, video.held.value?.url, context)
                } else {
                    assertTrue(
                        state is PlayerState.Error || state is PlayerState.Idle || state is PlayerState.Preparing,
                        "$context: $state",
                    )
                    assertNull(video.held.value?.url, context)
                }
            }
            player.release()
            runCurrent()
            assertNull(video.held.value?.url, "seed $seed: held after release")
        }
        assertTrue(failures > 0, "control: some prepares failed")
        assertTrue(replacedWhileParked > 0, "control: some steps ran over a parked load")
    }

    private companion object {
        const val SEEDS: Int = 200
        const val STEPS: Int = 16
        const val TIMEOUT_MS: Long = 1_000L
    }
}
