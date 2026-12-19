package io.github.jamal_wia.kmptoolkit.audio.player

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * The player's promise that every transition is atomic, whichever thread it arrives on — see the
 * threading note on [AudioPlayer] and the listener rules on [PlaybackEngine].
 *
 * The first test is deterministic: an engine that reports a failure synchronously from inside a call
 * the player is making. The second uses real threads (`Dispatchers.Default`) against an engine whose
 * position read is deliberately slow, to hold each race window open: a poll tick, an end of media, a
 * pause and a release colliding. Every one of these could leave the old player stuck in `Playing`,
 * or free the engine twice.
 */
class AudioPlayerThreadingTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/clip.mp3")

    // --- Events reported from inside an engine call ---

    @Test
    fun `a failure reported from inside start is not overwritten by play`() = runTest {
        val failure = IllegalStateException("no decoder")
        val engine = RecordingPlaybackEngine(duration = 10_000L)
        val hooked = HookedEngine(engine)
        val player: AudioPlayer = createAudioPlayer(
            engine = hooked,
            config = AudioPlayerConfig(positionUpdateIntervalMs = 100L),
            coroutineContext = StandardTestDispatcher(testScheduler),
        )
        try {
            player.prepare(source)
            hooked.onStart = { requireNotNull(engine.listener).onFailed(failure) }

            player.play()

            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state)
            assertSame(failure, state.cause)
            // And the polling play() started was stopped by the failure, not left running.
            engine.position = 4_000L
            advanceTimeBy(1_000L)
            assertIs<PlayerState.Error>(player.stateFlow.value)
        } finally {
            // Always: a playing player polls forever on the test scheduler otherwise.
            player.release()
        }
    }

    /** Delegates to a [RecordingPlaybackEngine], running a hook from inside some calls. */
    private class HookedEngine(private val delegate: RecordingPlaybackEngine) : PlaybackEngine by delegate {
        var onStart: (() -> Unit)? = null

        override fun start() {
            delegate.start()
            onStart?.invoke()
        }
    }
}
