package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoPlayerException
import java.io.FileNotFoundException
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Breaker round 3 of group grp-f (`kmptoolkit-audio-player-javafx`, ticket 7.0.0): attacks the round-2 fix of F-4 (the
 * identity-tracked cut in `withoutVideoTypes`). Contract: plan 3.7 and 6.3, no video type anywhere in a mapped cause
 * chain, and nothing rewritten that carries no video type. Attacks: a video type exactly at, just above and far below
 * the cut; a cycle that starts only after the cut; very deep chains (stack depth, termination); several video types;
 * the typed audio results of the mapping table over hostile chains.
 */
class JavaFxAudioEngineBreakerR3Test {

    private fun fxThreadUnresponsive(message: String = "busy"): Throwable =
        Class.forName("$VIDEO_JAVAFX.FxThreadUnresponsiveException")
            .getDeclaredConstructor(String::class.java)
            .newInstance(message) as Throwable

    private fun videoRuntimeUnavailable(cause: Throwable): JavaFxVideoPlayerException.RuntimeUnavailable =
        JavaFxVideoPlayerException.RuntimeUnavailable::class.java
            .getDeclaredConstructor(Throwable::class.java)
            .newInstance(cause)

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

    /** A video type placed at every depth around the cut (0..40): never left in the chain. */
    @Test
    fun `a video type at any depth around the cut is removed`() {
        for (links in 0..40) {
            val mapped: Throwable = mapJavaFxFailure(wrap(fxThreadUnresponsive("depth $links"), links))
            assertEquals(emptyList(), videoTypesInChain(mapped), "links=$links: chain of $mapped")
            assertTrue(
                generateSequence<Throwable>(mapped) { it.cause }.take(64).any { "depth $links" in it.message.orEmpty() } ||
                    links >= CUT,
                "links=$links: the diagnostic above the cut was lost from $mapped",
            )
        }
    }

    /** Defect class: a cycle entered only below the cut, the walk at the cut must still terminate and clean. */
    @Test
    fun `a cycle that starts below the cut terminates and leaves no video type`() {
        val loopTop = IllegalStateException("loop top")
        val video: Throwable = videoRuntimeUnavailable(loopTop)
        loopTop.initCause(video)
        val mapped: Throwable = mapJavaFxFailure(wrap(loopTop, CUT + 5))
        assertEquals(emptyList(), videoTypesInChain(mapped), "chain of $mapped")
    }

    /** Defect class: recursion depth / termination. 20,000 links over a video type: no StackOverflowError, no leak. */
    @Test
    fun `a twenty thousand link chain is cleaned without overflowing the stack`() {
        val mapped: Throwable = mapJavaFxFailure(wrap(fxThreadUnresponsive(), 20_000))
        assertEquals(emptyList(), videoTypesInChain(mapped))
        val clean: Throwable = FileNotFoundException("missing").also { it.initCause(wrap(IllegalArgumentException(), 20_000)) }
        assertSame(clean, mapJavaFxFailure(clean), "a chain without a video type must pass as the same instance")
    }

    /** Several video types in one chain, alternating with plain links: all removed, plain messages kept. */
    @Test
    fun `alternating video and plain links are all cleaned and the plain messages kept`() {
        var chain: Throwable = fxThreadUnresponsive("v-bottom")
        repeat(6) { index: Int ->
            chain = videoRuntimeUnavailable(IllegalStateException("plain $index", chain))
        }
        val mapped: Throwable = mapJavaFxFailure(chain)
        assertIs<JavaFxAudioPlayerException.RuntimeUnavailable>(mapped)
        assertEquals(emptyList(), videoTypesInChain(mapped), "chain of $mapped")
        val messages: String = generateSequence<Throwable>(mapped) { it.cause }.take(64).joinToString(" | ") { it.message.orEmpty() }
        for (index in 0 until 6) assertTrue("plain $index" in messages, "plain $index lost: $messages")
        assertTrue("v-bottom" in messages, "the bottom diagnostic lost: $messages")
    }

    /** The typed rows of the table stay typed, whatever hangs below them. */
    @Test
    fun `the released row stays typed and carries no video type`() {
        val mapped: Throwable = mapJavaFxFailure(VideoPlayerReleasedException())
        assertEquals("AudioPlayerReleasedException", mapped.javaClass.simpleName)
        assertEquals(emptyList(), videoTypesInChain(mapped))
    }

    private companion object {
        const val CUT: Int = 16
        const val VIDEO_ROOT: String = "io.github.jamal_wia.kmptoolkit.video."
        const val VIDEO_JAVAFX: String = "io.github.jamal_wia.kmptoolkit.video.player.javafx"
    }
}
