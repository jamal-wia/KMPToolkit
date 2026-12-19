package io.github.jamal_wia.kmptoolkit.video.player

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * The player's promise that every transition is atomic, whichever thread it arrives on — see the
 * threading note on [VideoPlayer] and the listener rules on [VideoPlaybackEngine].
 *
 * An engine reports an event synchronously from inside a call the player is making.
 */
@OptIn(ExperimentalAtomicApi::class)
class VideoPlayerThreadingTest {

    private val source: VideoSource = VideoSource.Remote("https://example.test/clip.mp4")

    // --- Events reported from inside an engine call ---

    @Test
    fun `a failure reported from inside start is not overwritten by play`() = runTest {
        val failure = IllegalStateException("no decoder")
        val engine = RecordingVideoPlaybackEngine(duration = 10_000L)
        val hooked = HookedEngine(engine)
        val player: VideoPlayer = createVideoPlayer(
            engine = hooked,
            config = VideoPlayerConfig(positionUpdateIntervalMs = 100L),
            coroutineContext = StandardTestDispatcher(testScheduler),
        )
        try {
            player.prepare(source)
            hooked.onStart = { requireNotNull(engine.listener).onFailed(failure) }

            player.play()

            val state: VideoPlayerState = player.stateFlow.value
            assertIs<VideoPlayerState.Error>(state)
            assertSame(failure, state.cause)
            // And the polling play() started was stopped by the failure, not left running.
            engine.position = 4_000L
            advanceTimeBy(1_000L)
            assertIs<VideoPlayerState.Error>(player.stateFlow.value)
            assertEquals(0L, player.playbackPositionFlow.value)
        } finally {
            // Always: a playing player polls forever on the test scheduler otherwise.
            player.release()
        }
    }

    @Test
    fun `an end reported from inside the restart of repeat mode one lands after the restart`() = runTest {
        val engine = RecordingVideoPlaybackEngine(duration = 10_000L)
        val hooked = HookedEngine(engine)
        val player: VideoPlayer = createVideoPlayer(
            engine = hooked,
            config = VideoPlayerConfig(positionUpdateIntervalMs = 100L),
            coroutineContext = StandardTestDispatcher(testScheduler),
        )
        try {
            player.prepare(source)
            player.play()
            player.setRepeatMode(RepeatMode.One)
            // The platform posts the end as the loop wraps; restarting, it reports the end again just as
            // the listener switches repeat off — all synchronously, from inside the restart's start().
            hooked.onStart = {
                hooked.onStart = null
                player.setRepeatMode(RepeatMode.Off)
                requireNotNull(engine.listener).onCompleted()
            }

            requireNotNull(engine.listener).onCompleted()

            // The second end is applied after the restart, not inside it and then overwritten by it.
            assertEquals(VideoPlayerState.Completed(10_000L), player.stateFlow.value)
            assertEquals(10_000L, player.playbackPositionFlow.value)
            assertEquals(2, engine.started)
            assertEquals(listOf(0L), engine.seekTargets)
            // Completed stops polling: a later tick must not resurrect Playing.
            engine.position = 3_000L
            advanceTimeBy(1_000L)
            assertEquals(VideoPlayerState.Completed(10_000L), player.stateFlow.value)
        } finally {
            // Always: a playing player polls forever on the test scheduler otherwise.
            player.release()
        }
    }

    @Test
    fun `a player call made from inside a transition runs at once instead of deadlocking`() = runTest {
        val engine = RecordingVideoPlaybackEngine(duration = 10_000L)
        val hooked = HookedEngine(engine)
        val player: VideoPlayer = createVideoPlayer(
            engine = hooked,
            coroutineContext = StandardTestDispatcher(testScheduler),
        )
        try {
            player.prepare(source)
            player.play()
            // Something the pause sets off — a collector running unconfined, say — calls the player
            // back on the same thread, in the middle of the pause.
            hooked.onPause = { player.setVolume(0.5f) }

            player.pause()

            assertIs<VideoPlayerState.Paused>(player.stateFlow.value)
            assertEquals(0.5f, player.volumeFlow.value)
            assertEquals(0.5f, engine.appliedVolume)
        } finally {
            // Always: a playing player polls forever on the test scheduler otherwise.
            player.release()
        }
    }

    /** Delegates to a [RecordingVideoPlaybackEngine], running a hook from inside some calls. */
    private class HookedEngine(private val delegate: RecordingVideoPlaybackEngine) : VideoPlaybackEngine by delegate {
        var onStart: (() -> Unit)? = null
        var onPause: (() -> Unit)? = null

        override fun start() {
            delegate.start()
            onStart?.invoke()
        }

        override fun pause() {
            delegate.pause()
            onPause?.invoke()
        }
    }
}
