package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 6 (mutation survivors of the hand mutants of `EngineAudioPlayer`): requirements that no test pinned.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerSurvivorsAdvP6Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/one.mp3")
    private val next: AudioSource = AudioSource.Remote("https://example.test/two.mp3")
    private val third: AudioSource = AudioSource.Remote("https://example.test/three.mp3")

    /**
     * `AudioPlayer.unload`: "If the engine throws while freeing its source, the player still ends Idle and the next prepare
     * works; the exception is rethrown." The source was freed (the engine was asked once), so nothing is held: the next prepare
     * must not ask the broken engine to free it a second time, or it would fail where the documented one works.
     */
    @Test
    fun `the prepare after an unload whose release threw works on an engine that still cannot release`() = runTest(timeout = 20.seconds) {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        val broken = IllegalStateException("release broke")
        try {
            player.prepare(source)
            engine.releaseFailure = broken

            val thrown: IllegalStateException = assertFailsWith { player.unload() }
            assertSame(broken, thrown)
            assertEquals(PlayerState.Idle, player.stateFlow.value)
            assertEquals(1, engine.releaseCount, "control: the player asked the engine to free the source once")

            player.prepare(next)

            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "the next prepare works, as documented")
            assertEquals(1, engine.releaseCount, "nothing was held, so nothing was freed a second time")
            // Control: with a source held again, a prepare does ask the engine to free it, and the broken engine makes it Error.
            player.prepare(third)
            assertEquals(2, engine.releaseCount, "control: a held source is freed by the next prepare")
            assertIs<PlayerState.Error>(player.stateFlow.value)
        } finally {
            engine.releaseFailure = null
            player.release()
            runCurrent()
        }
    }
}
