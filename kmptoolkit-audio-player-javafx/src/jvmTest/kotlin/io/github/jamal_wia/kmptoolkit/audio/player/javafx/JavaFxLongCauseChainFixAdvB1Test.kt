package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoPlayerException
import java.io.FileNotFoundException
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * Adversarial round 1, unit B, fixer test (advisor ruling on B3/B4): the JavaFX twin of
 * `VlcAudioCauseChainTest > a twenty thousand link chain is cleaned without overflowing the stack`, so both copies of
 * `withoutVideoTypes` are pinned to one rule: a video type far below the cut is gone, and a finite chain without one
 * comes back as the same instance.
 */
class JavaFxLongCauseChainFixAdvB1Test {

    private fun videoTypesInChain(failure: Throwable): List<String> {
        val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
        val leaked: MutableList<String> = mutableListOf()
        var current: Throwable? = failure
        while (current != null && seen.add(current)) {
            if (current.javaClass.name.startsWith("io.github.jamal_wia.kmptoolkit.video.")) leaked += current.javaClass.name
            current = current.cause
        }
        return leaked
    }

    private fun wrap(bottom: Throwable, links: Int): Throwable {
        var chain: Throwable = bottom
        repeat(links) { index: Int -> chain = IllegalStateException("link $index", chain) }
        return chain
    }

    private fun videoRuntimeUnavailable(cause: Throwable): Throwable =
        JavaFxVideoPlayerException.RuntimeUnavailable::class.java
            .getDeclaredConstructor(Throwable::class.java)
            .newInstance(cause)

    @Test
    fun `a twenty thousand link chain is cleaned without overflowing the stack`() {
        val video: Throwable = videoRuntimeUnavailable(IllegalStateException("root"))
        assertEquals(1, videoTypesInChain(wrap(video, 20_000)).size, "control: the input carries one video type")
        val mapped: Throwable = mapJavaFxFailure(wrap(video, 20_000))
        assertEquals(emptyList(), videoTypesInChain(mapped))
        val clean: Throwable = FileNotFoundException("missing").also { it.initCause(wrap(IllegalArgumentException(), 20_000)) }
        assertSame(clean, mapJavaFxFailure(clean), "a chain without a video type must pass as the same instance")
    }
}
