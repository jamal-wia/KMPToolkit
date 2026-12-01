package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcPlaybackException
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcUnavailableException
import java.io.FileNotFoundException
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Attacks on the cause-chain cleaner behind `mapVlcFailure`: a video type below the depth cap, in a cycle, in a very long
 * chain, alternating with plain links. The contract (plan 3.8 and 6.3) is absolute: no throwable whose class lies under
 * `io.github.jamal_wia.kmptoolkit.video` anywhere in the chain of a mapped failure, and a chain without one passes
 * unchanged.
 */
class VlcAudioCauseChainTest {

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

    private fun wrap(bottom: Throwable, links: Int): Throwable {
        var chain: Throwable = bottom
        repeat(links) { index: Int -> chain = IllegalStateException("link $index", chain) }
        return chain
    }

    private fun messages(failure: Throwable): String =
        generateSequence<Throwable>(failure) { it.cause }.take(64).joinToString(" | ") { it.message.orEmpty() }

    @Test
    fun `a video type at any depth around the cut is removed`() {
        for (links in 0..40) {
            val mapped: Throwable = mapVlcFailure(wrap(VlcPlaybackException("depth $links"), links))
            assertEquals(emptyList(), videoTypesInChain(mapped), "links=$links: chain of $mapped")
            assertTrue("depth $links" in messages(mapped) || links >= CUT, "links=$links: diagnostic lost from $mapped")
        }
    }

    @Test
    fun `a cyclic chain through a video type is cut without the video type`() {
        val plain = IllegalStateException("outer")
        val video = VlcUnavailableException("loop", plain)
        plain.initCause(video)
        assertEquals(1, videoTypesInChain(plain).size, "control: the cycle holds one video type")
        assertEquals(emptyList(), videoTypesInChain(mapVlcFailure(plain)))
    }

    @Test
    fun `a cycle that starts below the cut terminates and leaves no video type`() {
        val loopTop = IllegalStateException("loop top")
        loopTop.initCause(VlcUnavailableException("loop", loopTop))
        val mapped: Throwable = mapVlcFailure(wrap(loopTop, CUT + 5))
        assertEquals(emptyList(), videoTypesInChain(mapped), "chain of $mapped")
    }

    @Test
    fun `a cyclic chain under the Unavailable row is cut without the video type`() {
        val loopTop = IllegalStateException("loop top")
        val video = VlcUnavailableException("loop", loopTop)
        loopTop.initCause(video)
        val mapped: Throwable = mapVlcFailure(VlcUnavailableException("top", loopTop))
        assertIs<VlcAudioPlayerException.Unavailable>(mapped)
        assertEquals(emptyList(), videoTypesInChain(mapped), "chain of $mapped")
    }

    @Test
    fun `a twenty thousand link chain is cleaned without overflowing the stack`() {
        val mapped: Throwable = mapVlcFailure(wrap(VlcPlaybackException("deep"), 20_000))
        assertEquals(emptyList(), videoTypesInChain(mapped))
        val clean: Throwable = FileNotFoundException("missing").also { it.initCause(wrap(IllegalArgumentException(), 20_000)) }
        assertSame(clean, mapVlcFailure(clean), "a chain without a video type must pass as the same instance")
    }

    @Test
    fun `a long chain without a video type passes as the same instance`() {
        val missing = FileNotFoundException("no such file")
        missing.initCause(wrap(IllegalArgumentException("root"), CUT + 4))
        assertSame(missing, mapVlcFailure(missing))
    }

    @Test
    fun `alternating video and plain links are all cleaned and the plain messages kept`() {
        var chain: Throwable = VlcPlaybackException("v-bottom")
        repeat(6) { index: Int -> chain = VlcUnavailableException("video $index", IllegalStateException("plain $index", chain)) }
        val mapped: Throwable = mapVlcFailure(chain)
        assertIs<VlcAudioPlayerException.Unavailable>(mapped)
        assertEquals(emptyList(), videoTypesInChain(mapped), "chain of $mapped")
        val text: String = messages(mapped)
        for (index in 0 until 6) assertTrue("plain $index" in text, "plain $index lost: $text")
        assertTrue("v-bottom" in text, "the bottom diagnostic lost: $text")
    }

    private companion object {
        const val CUT: Int = 16
        const val VIDEO_ROOT: String = "io.github.jamal_wia.kmptoolkit.video."
    }
}
