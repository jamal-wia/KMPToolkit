package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Unit I, round 1 (attack character catalogue): the real iOS engine behind the shared player, through the public
 * `createAudioPlayer(engine, ...)`. Contract sentences: `AudioPlayer.unload` ("a prepare still loading is abandoned",
 * "the next prepare works"), `AudioPlayer.release` ("stops all internal work, for good"), the load timeout ("ends in
 * Error holding an AudioPlayerLoadTimeoutException") and `PlaybackEngine` ("Cancelled, it leaves nothing loaded").
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineWithPlayerAdvI1Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private suspend fun drainMain() {
        repeat(5) { withContext(Dispatchers.Main) { } }
    }

    private fun config(): AudioPlayerConfig =
        AudioPlayerConfig(positionUpdateIntervalMs = 50L, loadTimeout = 1_500.milliseconds)

    /** A load that times out ends in Error with the timeout exception, leaves nothing loaded, and the next prepare works. */
    @Test
    fun aTimedOutLoadLeavesNothingLoadedAndTheNextPrepareReachesReady() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val player: AudioPlayer = createAudioPlayer(engine, config(), Dispatchers.Default)
        try {
            runCatching { player.prepare(AudioSource.Remote("http://10.255.255.1/never.m4a")) }
            awaitCondition("the player to settle in Error") { player.stateFlow.value is PlayerState.Error }
            val error: PlayerState.Error = assertIs(player.stateFlow.value)
            assertIs<AudioPlayerLoadTimeoutException>(error.cause, "the Error must hold the timeout exception")
            drainMain()
            assertFalse(engine.hasPlayer, "the timed-out load left a session loaded")

            player.prepare(AudioSource.File(movie.path))
            val ready: PlayerState.Ready = assertIs(player.stateFlow.value)
            assertTrue(ready.duration > 0L, "the next prepare must report a length")
        } finally {
            player.release()
        }
    }

    /** unload while playing: Idle, nothing loaded, quiet, and a later prepare plays to a Completed. */
    @Test
    fun anUnloadWhilePlayingEndsIdleLeavesNothingAndTheNextPrepareCompletes() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val player: AudioPlayer = createAudioPlayer(engine, config(), Dispatchers.Default)
        try {
            player.prepare(AudioSource.File(movie.path))
            player.play()
            awaitCondition("Playing") { player.stateFlow.value is PlayerState.Playing }
            player.unload()
            assertEquals(PlayerState.Idle, player.stateFlow.value)
            drainMain()
            assertFalse(engine.hasPlayer, "unload left a session loaded")
            awaitMonitorIntervals(movie.path)
            assertEquals(PlayerState.Idle, player.stateFlow.value, "the unloaded player left Idle by itself")
            assertEquals(0L, player.playbackPositionFlow.value)

            player.prepare(AudioSource.File(movie.path))
            player.play()
            awaitCondition("Completed after the reload") { player.stateFlow.value is PlayerState.Completed }
        } finally {
            player.release()
        }
    }

    /** release while playing: stops all internal work for good; the engine holds nothing and the state stays put. */
    @Test
    fun aReleaseWhilePlayingStopsEverythingForGood() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val player: AudioPlayer = createAudioPlayer(engine, config(), Dispatchers.Default)
        player.prepare(AudioSource.File(movie.path))
        player.play()
        awaitCondition("Playing") { player.stateFlow.value is PlayerState.Playing }
        player.release()
        val atRelease: PlayerState = player.stateFlow.value
        drainMain()
        assertFalse(engine.hasPlayer, "release left a session loaded")
        awaitMonitorIntervals(movie.path)
        assertEquals(atRelease, player.stateFlow.value, "the released player changed state afterwards")
        assertEquals(PlayerState.Idle, atRelease, "a released player is Idle")
    }

    /** replay after Completed: Playing again and a second Completed. */
    @Test
    fun aReplayAfterCompletedPlaysAgainAndCompletesAgain() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val player: AudioPlayer = createAudioPlayer(engine, config(), Dispatchers.Default)
        try {
            player.prepare(AudioSource.File(movie.path))
            player.play()
            awaitCondition("the first Completed") { player.stateFlow.value is PlayerState.Completed }
            player.replay()
            awaitCondition("Playing again") { player.stateFlow.value is PlayerState.Playing }
            awaitCondition("the second Completed") { player.stateFlow.value is PlayerState.Completed }
        } finally {
            player.release()
        }
    }

    /** RepeatMode.One: the source wraps at its end and the player never reaches Completed. */
    @Test
    fun repeatOneWrapsAtTheEndAndNeverCompletes() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val player: AudioPlayer = createAudioPlayer(engine, config(), Dispatchers.Default)
        try {
            player.setRepeatMode(RepeatMode.One)
            player.prepare(AudioSource.File(movie.path))
            player.play()
            var highest = 0L
            awaitCondition("the position to wrap around (highest $highest)") {
                val state: PlayerState = player.stateFlow.value
                check(state !is PlayerState.Completed && state !is PlayerState.Error) { "state $state" }
                val position: Long = player.playbackPositionFlow.value
                if (position > highest) highest = position
                highest > 1_000L && position < highest - 500L
            }
            assertTrue(player.stateFlow.value is PlayerState.Playing, "state ${player.stateFlow.value}")
        } finally {
            player.release()
        }
    }

    /** The public iOS factory with its default (main) polling context: prepare, play, pause, seek, resume, complete. */
    @Test
    fun thePublicIosFactoryPlaysSeeksAndCompletesWithPollingOnTheMainThread() = runPumped {
        val player: AudioPlayer = createAudioPlayer(
            config = config(),
            managesAudioSession = false,
            coroutineContext = Dispatchers.Main,
        )
        try {
            player.prepare(AudioSource.File(movie.path))
            assertIs<PlayerState.Ready>(player.stateFlow.value)
            player.play()
            awaitCondition("Playing") { player.stateFlow.value is PlayerState.Playing }
            player.pause()
            awaitCondition("Paused") { player.stateFlow.value is PlayerState.Paused }
            player.seekTo(1_200L)
            awaitCondition("the paused position to be the target") {
                val state: PlayerState = player.stateFlow.value
                state is PlayerState.Paused && state.currentPosition in 1_150L..1_300L
            }
            player.play()
            awaitCondition("Completed") { player.stateFlow.value is PlayerState.Completed }
        } finally {
            player.release()
        }
    }
}
