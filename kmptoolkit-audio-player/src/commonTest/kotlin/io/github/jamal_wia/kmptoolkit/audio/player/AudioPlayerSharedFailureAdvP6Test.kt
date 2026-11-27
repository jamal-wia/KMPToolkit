package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 6 (hostile engine): an engine that throws ONE exception instance from several of its calls (the usual shape of a
 * "broken engine" double: `private val broken = IllegalStateException()` thrown by every method).
 *
 * Contract sentences: `AudioPlayer.prepare` "Failure is reported, not thrown ... the call itself returns normally";
 * `PlaybackEngine` "If a method throws anyway, the player settles instead of wedging: a failing `prepare` step ends in
 * [PlayerState.Error]".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerSharedFailureAdvP6Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    @Test
    fun `control - two different exceptions from a setting and from release end in Error with the release failure attached`() =
        runTest(timeout = 20.seconds) {
            val settingFailure = IllegalStateException("setting refused")
            val releaseFailure = IllegalStateException("release refused")
            val engine = RecordingPlaybackEngine().apply {
                this.settingFailure = settingFailure
                this.releaseFailure = releaseFailure
            }
            val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
            try {
                player.prepare(source)
                val state: PlayerState = player.stateFlow.value
                assertIs<PlayerState.Error>(state)
                assertSame(settingFailure, state.cause)
                assertTrue(state.cause.suppressedExceptions.contains(releaseFailure), "the release failure rides along")
                assertEquals(1, engine.releaseCount, "control: the player tried to free the source")
            } finally {
                engine.releaseFailure = null
                player.release()
            }
        }

    @Test
    fun `one exception thrown by a setting and by release still ends prepare in Error and returns normally`() =
        runTest(timeout = 20.seconds) {
            val broken = IllegalStateException("broken engine")
            val engine = RecordingPlaybackEngine().apply {
                settingFailure = broken
                releaseFailure = broken
            }
            val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
            var escaped: Throwable? = null
            try {
                try {
                    player.prepare(source)
                } catch (cause: Throwable) {
                    escaped = cause
                }
                assertNull(escaped, "prepare reports a failure and returns normally, it threw: $escaped")
                val state: PlayerState = player.stateFlow.value
                assertIs<PlayerState.Error>(state, "the state after the prepare was $state")
                assertSame(broken, state.cause)
                assertEquals(1, engine.releaseCount, "control: the player tried to free the source")
            } finally {
                engine.releaseFailure = null
                player.release()
            }
        }
}
