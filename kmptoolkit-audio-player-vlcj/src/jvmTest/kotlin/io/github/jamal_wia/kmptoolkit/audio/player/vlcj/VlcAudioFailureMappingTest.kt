package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcPlaybackException
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcUnavailableException
import java.io.FileNotFoundException
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException

/**
 * The failure-mapping table of the VLCJ audio engine (plan 3.8) and the rule of plan 6.3: no video type anywhere in what
 * a consumer can reach, the error itself and every link of its cause chain.
 */
class VlcAudioFailureMappingTest {

    /** Every class of the chain (cycle-safe) whose name lies in a video package of the suite. */
    private fun videoTypesInChain(failure: Throwable): List<String> {
        val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
        val leaked: MutableList<String> = mutableListOf()
        var current: Throwable? = failure
        while (current != null && seen.add(current)) {
            val name: String = current.javaClass.name
            if (name.startsWith(VIDEO_ROOT)) leaked += name
            current = current.cause
        }
        return leaked
    }

    private fun assertNoVideoType(failure: Throwable) {
        assertEquals(emptyList(), videoTypesInChain(failure), "video types in the chain of $failure")
    }

    @Test
    fun `a missing libVLC maps to Unavailable carrying the message and the original cause`() {
        val original = UnsatisfiedLinkError("libvlc.dylib: incompatible architecture")
        val mapped: Throwable = mapVlcFailure(VlcUnavailableException("libvlc was not found", original))
        assertIs<VlcAudioPlayerException.Unavailable>(mapped)
        assertEquals("libvlc was not found", mapped.message)
        assertSame(original, mapped.cause)
        assertNoVideoType(mapped)
    }

    @Test
    fun `a missing libVLC without a cause maps to Unavailable without a cause`() {
        val mapped: Throwable = mapVlcFailure(VlcUnavailableException("libvlc was not found"))
        assertIs<VlcAudioPlayerException.Unavailable>(mapped)
        assertNull(mapped.cause)
        assertNoVideoType(mapped)
    }

    @Test
    fun `an Unavailable whose cause chain holds video types keeps the diagnostics and drops the types`() {
        val bottom = VlcPlaybackException("bottom diagnostic")
        val middle = IllegalStateException("middle", bottom)
        val mapped: Throwable = mapVlcFailure(VlcUnavailableException("top", VlcUnavailableException("inner", middle)))
        assertIs<VlcAudioPlayerException.Unavailable>(mapped)
        assertNoVideoType(mapped)
        val messages: String = generateSequence<Throwable>(mapped) { it.cause }.take(10).joinToString(" | ") { it.message.orEmpty() }
        for (kept in listOf("top", "inner", "middle", "bottom diagnostic")) {
            assertTrue(kept in messages, "$kept lost from the chain: $messages")
        }
    }

    @Test
    fun `a VLC playback failure maps to Playback with the message and no cause`() {
        val mapped: Throwable = mapVlcFailure(VlcPlaybackException("VLC could not open the source"))
        assertIs<VlcAudioPlayerException.Playback>(mapped)
        assertEquals("VLC could not open the source", mapped.message)
        assertNull(mapped.cause)
        assertNoVideoType(mapped)
    }

    @Test
    fun `a released video player maps to the audio released exception`() {
        val mapped: Throwable = mapVlcFailure(VideoPlayerReleasedException())
        assertIs<AudioPlayerReleasedException>(mapped)
        assertNoVideoType(mapped)
    }

    @Test
    fun `every other failure without a video type passes as the same instance`() {
        val missing = FileNotFoundException("no such file")
        val blank = IllegalArgumentException("blank path")
        val cancellation = CancellationException("cancelled")
        assertSame(missing, mapVlcFailure(missing))
        assertSame(blank, mapVlcFailure(blank))
        assertSame(cancellation, mapVlcFailure(cancellation))
    }

    @Test
    fun `a typed platform failure over a video cause stays plain and loses the video type`() {
        val failure = FileNotFoundException("no such file")
        failure.initCause(VlcPlaybackException("hidden below"))
        val mapped: Throwable = mapVlcFailure(failure)
        assertNoVideoType(mapped)
        assertTrue("no such file" in mapped.message.orEmpty(), "message lost: ${mapped.message}")
        assertTrue("hidden below" in generateSequence(mapped) { it.cause }.joinToString { it.message.orEmpty() })
    }

    @Test
    fun `a video exception of another kind arriving as the error becomes a plain exception`() {
        // A video type the table does not name (the released exception with a cause chain of its own).
        val mapped: Throwable = withoutVideoTypes(VideoPlayerReleasedException().also { it.initCause(VlcPlaybackException("x")) })
        assertNoVideoType(mapped)
        assertIs<IllegalStateException>(mapped)
    }

    @Test
    fun `the audio exception types carry a diagnostic message and share one sealed parent`() {
        val unavailable = VlcAudioPlayerException.Unavailable("no libvlc", null)
        val playback = VlcAudioPlayerException.Playback("cannot play")
        assertIs<VlcAudioPlayerException>(unavailable)
        assertIs<VlcAudioPlayerException>(playback)
        assertIs<IllegalStateException>(unavailable)
        assertEquals("no libvlc", unavailable.message)
        assertEquals("cannot play", playback.message)
    }

    private companion object {
        const val VIDEO_ROOT: String = "io.github.jamal_wia.kmptoolkit.video."
    }
}
