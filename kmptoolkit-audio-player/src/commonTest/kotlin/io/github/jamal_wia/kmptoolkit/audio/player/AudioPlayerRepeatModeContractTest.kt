package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/** `RepeatMode` (PLAN 3.2, 5.3 "RepeatMode in completion"): the engine loops, and the player never reaches Completed under One. */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerRepeatModeContractTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private fun TestScope.newPlayer(engine: RecordingPlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))

    private fun RecordingPlaybackEngine.reportEnd() {
        position = duration
        requireNotNull(listener).onCompleted()
    }

    @Test
    fun `the default is Off and the mode reaches the engine as looping`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        assertEquals(RepeatMode.Off, player.repeatModeFlow.value)

        player.setRepeatMode(RepeatMode.One)
        assertEquals(RepeatMode.One, player.repeatModeFlow.value)
        assertFalse(engine.appliedLooping, "nothing is loaded: the next load gets it")

        player.prepare(source)
        assertTrue(engine.appliedLooping)

        player.setRepeatMode(RepeatMode.Off)
        assertFalse(engine.appliedLooping, "pushed at once while a source is loaded")
        player.setRepeatMode(RepeatMode.One)
        assertTrue(engine.appliedLooping)
        player.release()
    }

    @Test
    fun `the mode survives unload and the next source loops`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.setRepeatMode(RepeatMode.One)
        player.unload()
        engine.appliedLooping = false // a platform handle forgets it with the source
        assertEquals(RepeatMode.One, player.repeatModeFlow.value)
        player.prepare(source)
        assertTrue(engine.appliedLooping)
        player.release()
    }

    @Test
    fun `under One a completion while Playing restarts at zero without ever reaching Completed`() = runTest {
        val engine = RecordingPlaybackEngine(duration = 4_000L)
        val player: AudioPlayer = newPlayer(engine)
        val seen: MutableList<PlayerState> = mutableListOf()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { player.stateFlow.collect { seen += it } }
        player.prepare(source)
        player.setRepeatMode(RepeatMode.One)
        player.play()
        val startsBefore: Int = engine.started

        engine.reportEnd()

        assertEquals(PlayerState.Playing(4_000L, 0L), player.stateFlow.value)
        assertEquals(0L, player.playbackPositionFlow.value)
        assertEquals(0L, engine.seekTargets.last(), "rewound to the start")
        assertEquals(startsBefore + 1, engine.started, "and started again")
        assertTrue(seen.none { it is PlayerState.Completed }, "Completed under One: $seen")

        // And again: every end restarts.
        engine.reportEnd()
        assertEquals(PlayerState.Playing(4_000L, 0L), player.stateFlow.value)
        assertEquals(startsBefore + 2, engine.started)
        player.release()
    }

    @Test
    fun `under One a completion while Paused rewinds and stays paused`() = runTest {
        val engine = RecordingPlaybackEngine(duration = 4_000L)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        player.seekTo(3_000L)
        player.pause()
        player.setRepeatMode(RepeatMode.One)
        val startsBefore: Int = engine.started

        engine.reportEnd()

        assertEquals(PlayerState.Paused(4_000L, 0L), player.stateFlow.value)
        assertEquals(0L, player.playbackPositionFlow.value)
        assertEquals(0L, engine.seekTargets.last())
        assertEquals(startsBefore, engine.started, "a paused player must not start")
        player.release()
    }

    @Test
    fun `under One a completion while Ready is ignored`() = runTest {
        val engine = RecordingPlaybackEngine(duration = 4_000L)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.setRepeatMode(RepeatMode.One)
        val seeks: Int = engine.seekTargets.size

        engine.reportEnd()

        assertEquals(PlayerState.Ready(4_000L), player.stateFlow.value)
        assertEquals(seeks, engine.seekTargets.size)
        player.release()
    }

    @Test
    fun `under Off a completion reaches Completed`() = runTest {
        val engine = RecordingPlaybackEngine(duration = 4_000L)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()

        engine.reportEnd()

        assertEquals(PlayerState.Completed(4_000L), player.stateFlow.value)
        assertEquals(4_000L, player.playbackPositionFlow.value)
        player.release()
    }

    @Test
    fun `the mode is read when the completion is handled so a toggle at the instant of the end decides it`() = runTest {
        val engine = RecordingPlaybackEngine(duration = 4_000L)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.setRepeatMode(RepeatMode.One)
        player.play()

        // One was on when the end was reached, but the user turns it off just before the completion is handled.
        player.setRepeatMode(RepeatMode.Off)
        engine.reportEnd()
        assertEquals(PlayerState.Completed(4_000L), player.stateFlow.value)

        // The other way round: replay with One on, and the next end loops.
        player.setRepeatMode(RepeatMode.One)
        player.replay()
        assertIs<PlayerState.Playing>(player.stateFlow.value)
        engine.reportEnd()
        assertEquals(PlayerState.Playing(4_000L, 0L), player.stateFlow.value)
        player.release()
    }

    @Test
    fun `setRepeatMode on a released player does not touch the engine`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.release()
        engine.appliedLooping = false

        player.setRepeatMode(RepeatMode.One)

        assertFalse(engine.appliedLooping)
    }
}
