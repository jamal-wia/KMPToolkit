package io.github.jamal_wia.kmptoolkit.audio.player.testing

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackRefusedException
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/** A play the platform refuses: a typed refusal, a paused player with its source, and a later play that works. */
class RefusedPlayTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/voice.m4a")
    private val refusal = PlaybackRefusedException("test", 1L)

    private fun TestScope.newPlayer(engine: FakePlaybackEngine): AudioPlayer = createAudioPlayer(
        engine = engine,
        coroutineContext = StandardTestDispatcher(testScheduler),
    )

    @Test
    fun `a refused play leaves the source loaded and paused with the refusal readable`() = runTest {
        val engine = FakePlaybackEngine(durationMs = 30_000L)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        engine.startRefusal = refusal

        player.play()

        assertEquals(PlayerState.Paused(30_000L, 0L), player.stateFlow.value)
        assertSame(refusal, player.playRefusalFlow.value)
        assertFalse(engine.isPlaying)
        player.release()
    }

    @Test
    fun `the refusal is there when the paused state is observed`() = runTest {
        val engine = FakePlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        val seen: MutableList<PlaybackRefusedException?> = mutableListOf()
        val watching = launch(UnconfinedTestDispatcher(testScheduler)) {
            player.stateFlow.collect { if (it is PlayerState.Paused) seen.add(player.playRefusalFlow.value) }
        }
        engine.startRefusal = refusal

        player.play()

        assertEquals(listOf<PlaybackRefusedException?>(refusal), seen)
        watching.cancel()
        player.release()
    }

    @Test
    fun `playing again works once the platform lets it and clears the refusal`() = runTest {
        val engine = FakePlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        engine.startRefusal = refusal
        player.play()

        engine.startRefusal = null
        player.play()

        assertTrue(player.stateFlow.value is PlayerState.Playing)
        assertNull(player.playRefusalFlow.value)
        assertTrue(engine.isPlaying)
        player.release()
    }

    @Test
    fun `a new source unload and release start without the refusal of the one before`() = runTest {
        val engine = FakePlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        engine.startRefusal = refusal

        player.prepare(source)
        player.play()
        player.prepare(source)
        assertNull(player.playRefusalFlow.value)

        player.play()
        player.unload()
        assertNull(player.playRefusalFlow.value)

        player.prepare(source)
        player.play()
        player.release()
        assertNull(player.playRefusalFlow.value)
    }

    @Test
    fun `a refused replay and a refused play from the end stay paused at the start`() = runTest {
        val engine = FakePlaybackEngine(durationMs = 5_000L)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        engine.completePlayback()
        engine.startRefusal = refusal

        player.replay()

        assertEquals(PlayerState.Paused(5_000L, 0L), player.stateFlow.value)
        assertSame(refusal, player.playRefusalFlow.value)

        // From Completed, then from a pause with the playhead on the end.
        engine.startRefusal = null
        player.play()
        engine.completePlayback()
        engine.startRefusal = refusal
        player.play()
        assertEquals(PlayerState.Paused(5_000L, 0L), player.stateFlow.value)
        assertSame(refusal, player.playRefusalFlow.value)

        engine.startRefusal = null
        player.play()
        player.pause()
        player.seekTo(5_000L)
        engine.startRefusal = refusal
        player.play()
        assertEquals(PlayerState.Paused(5_000L, 0L), player.stateFlow.value)
        assertSame(refusal, player.playRefusalFlow.value)
        player.release()
    }

    @Test
    fun `a refusal that reaches a player that is not playing is ignored`() = runTest {
        val engine = FakePlaybackEngine(durationMs = 5_000L)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        engine.startRefusal = refusal

        engine.start()
        assertEquals(PlayerState.Ready(5_000L), player.stateFlow.value)
        assertNull(player.playRefusalFlow.value)

        engine.startRefusal = null
        player.play()
        player.pause()
        engine.startRefusal = refusal
        engine.start()
        assertEquals(PlayerState.Paused(5_000L, 0L), player.stateFlow.value)
        assertNull(player.playRefusalFlow.value)

        player.unload()
        engine.start()
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertNull(player.playRefusalFlow.value)
        player.release()
    }
}
