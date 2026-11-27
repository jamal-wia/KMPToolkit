package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerEntryCancelSuspectAdvP5Test{

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private val made: MutableList<AudioPlayer> = mutableListOf()

    private fun suspectTest(block: suspend TestScope.() -> Unit) = runTest {
        try {
            block()
        } finally {
            made.forEach { it.release() }
            made.clear()
        }
    }

    /**
     * AudioPlayer.playbackPositionFlow: "it is `0` in [PlayerState.Idle] and after [prepare], [stop], [unload] and [release]";
     * docs 03-guide: "polling stops entirely whenever the state is not `Playing`". A `prepare` whose caller is already
     * cancelled when it begins still tears the playing source down (the cancel path frees the engine and settles on Idle),
     * but it never reached the step that stops the poll and that resets the playhead: the player is Idle with the old
     * position and a poll that keeps ticking.
     */
    @Test
    fun `a prepare cancelled before it starts over a playing source leaves Idle at zero with no poll`() = suspectTest {
        val engine = RecordingPlaybackEngine()
        val timers = CountingDispatcherAdvP4(StandardTestDispatcher(testScheduler))
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), timers)
        made += player
        player.prepare(source)
        player.play()
        engine.position = 4_000L
        advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS + 1L)
        runCurrent()
        assertEquals(PlayerState.Playing(10_000L, 4_000L), player.stateFlow.value, "control: the source is playing")
        val armedWhilePlaying: Int = timers.armed.value

        val caller = launch(start = CoroutineStart.ATOMIC) { player.prepare(AudioSource.Remote("https://example.test/other.mp3")) }
        caller.cancelAndJoin()
        runCurrent()

        val state: PlayerState = player.stateFlow.value
        assertTrue(state !is PlayerState.Playing, "control: the cancelled prepare ended the playing source, state is $state")
        val problems: MutableList<String> = mutableListOf()
        if (state is PlayerState.Idle && player.playbackPositionFlow.value != 0L) {
            problems += "Idle with the playhead ${player.playbackPositionFlow.value} of the source that was dropped"
        }
        val before: Int = timers.armed.value
        advanceTimeBy(1_000L)
        runCurrent()
        if (timers.armed.value != before) {
            problems += "the position poll keeps ticking in state $state (armed $before -> ${timers.armed.value}, $armedWhilePlaying while playing)"
        }
        assertEquals(emptyList(), problems)
    }
}
