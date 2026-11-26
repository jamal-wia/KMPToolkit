package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcPlaybackException
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcUnavailableException
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * What a consumer reads from `stateFlow` (plan 6.3, "no video type escapes"): for a failure of the load and for a failure
 * after the load, through the real player over `FakeVideoPlaybackEngine`, the error is the audio type and no video type
 * is anywhere in its cause chain. The causes of the failures carry video types on purpose.
 */
class VlcAudioErrorChainEndToEndTest {

    private fun videoTypesInChain(failure: Throwable): List<String> {
        val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
        val leaked: MutableList<String> = mutableListOf()
        var current: Throwable? = failure
        while (current != null && seen.add(current)) {
            if (current.javaClass.name.startsWith(VIDEO_ROOT)) leaked += current.javaClass.name
            current = current.cause
        }
        return leaked
    }

    private fun engineOver(fake: FakeVideoPlaybackEngine): PlaybackEngine =
        vlcjAudioEngine(emptyList(), null, emptyList()) { _, _ -> fake }

    private fun errorAfterPrepare(fake: FakeVideoPlaybackEngine): Throwable {
        val player: AudioPlayer = createAudioPlayer(engineOver(fake))
        try {
            runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.File("/clip.mp3")) } }
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state)
            return state.cause
        } finally {
            player.release()
        }
    }

    @Test
    fun `a load that finds no libVLC reports Unavailable with no video type in the chain`() {
        val fake = FakeVideoPlaybackEngine(1_000L)
        fake.loadFailure = VlcUnavailableException("libvlc was not found", VlcPlaybackException("inner video cause"))
        val cause: Throwable = errorAfterPrepare(fake)
        assertIs<VlcAudioPlayerException.Unavailable>(cause)
        assertEquals(emptyList(), videoTypesInChain(cause), "chain of $cause")
    }

    @Test
    fun `a load that VLC refuses reports Playback with no video type in the chain`() {
        val fake = FakeVideoPlaybackEngine(1_000L)
        fake.loadFailure = VlcPlaybackException("VLC could not open the source")
        val cause: Throwable = errorAfterPrepare(fake)
        assertIs<VlcAudioPlayerException.Playback>(cause)
        assertEquals(emptyList(), videoTypesInChain(cause), "chain of $cause")
    }

    @Test
    fun `an error VLC reports after the load reaches the state as Playback`() {
        val fake = FakeVideoPlaybackEngine(1_000L)
        val player: AudioPlayer = createAudioPlayer(engineOver(fake))
        try {
            runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.File("/clip.mp3")) } }
            assertIs<PlayerState.Ready>(player.stateFlow.value)
            player.play()
            fake.failPlayback(VlcPlaybackException("VLC reported an error while playing the source"))
            val state: PlayerState =
                runBlocking { withTimeout(BOUND_MS) { player.stateFlow.first { it is PlayerState.Error } } }
            assertIs<PlayerState.Error>(state)
            assertIs<VlcAudioPlayerException.Playback>(state.cause)
            assertEquals(emptyList(), videoTypesInChain(state.cause), "chain of ${state.cause}")
        } finally {
            player.release()
        }
    }

    @Test
    fun `a failure after the load with a video cause chain reaches the state without a video type`() {
        val fake = FakeVideoPlaybackEngine(1_000L)
        val player: AudioPlayer = createAudioPlayer(engineOver(fake))
        try {
            runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.File("/clip.mp3")) } }
            player.play()
            fake.failPlayback(IllegalStateException("wrapper", VlcUnavailableException("video cause", null)))
            val state: PlayerState =
                runBlocking { withTimeout(BOUND_MS) { player.stateFlow.first { it is PlayerState.Error } } }
            assertIs<PlayerState.Error>(state)
            assertEquals(emptyList(), videoTypesInChain(state.cause), "chain of ${state.cause}")
        } finally {
            player.release()
        }
    }

    @Test
    fun `a load of a released video engine does not leak the video released type`() {
        val fake = FakeVideoPlaybackEngine(1_000L)
        fake.loadFailure = io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException()
        val cause: Throwable = errorAfterPrepare(fake)
        assertIs<AudioPlayerReleasedException>(cause)
        assertEquals(emptyList(), videoTypesInChain(cause))
    }

    private companion object {
        const val BOUND_MS: Long = 10_000L
        const val VIDEO_ROOT: String = "io.github.jamal_wia.kmptoolkit.video."
    }
}
