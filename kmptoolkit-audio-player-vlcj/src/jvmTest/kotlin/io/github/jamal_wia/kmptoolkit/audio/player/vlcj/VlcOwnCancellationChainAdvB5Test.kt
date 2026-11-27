package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcPlaybackException
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 5, unit B, character hostile-engine: a video engine whose `load` throws a `CancellationException`
 * of its own while the player still wants the load, and that exception carries a video type as its cause.
 *
 * Sentences checked: PlaybackEngine.load "A CancellationException thrown while the player still wants the load is a
 * failure like any other" and `mapVlcFailure` KDoc "so no video type reaches a consumer, neither as the error nor
 * anywhere in its cause chain". The bridge's KDoc says a CancellationException is rethrown as it is; the player
 * surfaces the cause of a failed prepare unchanged as `PlayerState.Error`.
 */
class VlcOwnCancellationChainAdvB5Test {

    private fun videoTypesInChain(failure: Throwable): List<String> {
        val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
        val leaked: MutableList<String> = mutableListOf()
        var current: Throwable? = failure
        while (current != null && seen.add(current)) {
            if (current.javaClass.name.startsWith("io.github.jamal_wia.kmptoolkit.video")) leaked += current.javaClass.name
            current = current.cause
        }
        return leaked
    }

    private fun errorAfterPrepare(failure: Throwable): Throwable {
        val fake = FakeVideoPlaybackEngine(1_000L)
        fake.loadFailure = failure
        val player: AudioPlayer = createAudioPlayer(vlcjAudioEngine(emptyList(), null, emptyList()) { _, _ -> fake })
        try {
            runBlocking { withTimeout(10_000L) { player.prepare(AudioSource.File("/clip.mp3")) } }
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state, "state after prepare: $state")
            return state.cause
        } finally {
            player.release()
        }
    }

    @Test
    fun `a failure with a video cause that is not a cancellation never leaks the video type (control)`() {
        val cause: Throwable = errorAfterPrepare(IllegalStateException("outer", VlcPlaybackException("inner video cause")))
        assertEquals(emptyList(), videoTypesInChain(cause), "chain of $cause")
    }

    @Test
    fun `an own cancellation of the video engine with a video cause leaks no video type`() {
        val cause: Throwable = errorAfterPrepare(CancellationException("engine timeout", VlcPlaybackException("inner video cause")))
        assertEquals(emptyList(), videoTypesInChain(cause), "chain of $cause")
    }
}
