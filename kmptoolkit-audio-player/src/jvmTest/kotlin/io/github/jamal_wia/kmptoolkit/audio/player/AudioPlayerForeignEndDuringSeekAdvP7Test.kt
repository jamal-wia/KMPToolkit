package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 7: an end delivered on the platform thread while a seek that moves AWAY from the end is inside the engine,
 * on a source of unknown length. PlaybackEngine: "A completion describes the playhead when it was reported" and "The player
 * can drop a completion as stale only when it hears it before the superseding call returns"; docs 04: the completion is
 * kept for an unknown length only when it is reported "from inside seekTo" and the seek "landed on the end".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerForeignEndDuringSeekAdvP7Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    /** The end callback fires on its own thread while `seekTo` runs, before the seek has moved the playhead. */
    private class EndRacingSeekEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var endOnNextSeek: Boolean = false
        var delivered: Int = 0

        override fun seekTo(positionMs: Long) {
            if (endOnNextSeek) {
                endOnNextSeek = false
                val listener: PlaybackEngineListener = inner.listener!!
                val platform: Thread = thread(name = "p7-platform-end") { listener.onCompleted() }
                platform.join(10_000L)
                if (!platform.isAlive) delivered++
            }
            inner.seekTo(positionMs)
        }
    }

    private fun scenario(duration: Long, block: suspend TestScope.(AudioPlayer, EndRacingSeekEngine) -> Unit) =
        runTest(timeout = 60.seconds) {
            val engine = EndRacingSeekEngine(RecordingPlaybackEngine(duration = duration))
            val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
            try {
                player.prepare(source)
                player.play()
                engine.inner.position = 10_000L
                block(player, engine)
            } finally {
                player.release()
            }
        }

    @Test
    fun `control - a seek back on a known length drops the end heard during it`() = scenario(duration = 10_000L) { player, engine ->
        engine.endOnNextSeek = true
        player.seekBackward(8_000L)
        runCurrent()
        assertEquals(1, engine.delivered, "control: the end was delivered during the seek")
        assertEquals(PlayerState.Playing(10_000L, 2_000L), player.stateFlow.value)
    }

    @Test
    fun `a seek back on an unknown length is not turned into a completion`() = scenario(duration = 0L) { player, engine ->
        engine.endOnNextSeek = true
        player.seekBackward(8_000L)
        runCurrent()
        assertEquals(1, engine.delivered, "control: the end was delivered during the seek")
        assertEquals(2_000L, engine.inner.position, "control: the seek landed away from the end")
        assertIs<PlayerState.Playing>(player.stateFlow.value, "a seek away from the end ended in " + player.stateFlow.value)
    }

    @Test
    fun `replay on an unknown length is not turned into a completion over a running engine`() = scenario(duration = 0L) { player, engine ->
        player.pause()
        val startedBefore: Int = engine.inner.started
        engine.endOnNextSeek = true
        player.replay()
        runCurrent()
        assertEquals(1, engine.delivered, "control: the end was delivered during the seek")
        assertTrue(engine.inner.started > startedBefore, "control: replay started the engine")
        assertIs<PlayerState.Playing>(player.stateFlow.value, "replay ended in " + player.stateFlow.value + " with the engine started")
    }
}
