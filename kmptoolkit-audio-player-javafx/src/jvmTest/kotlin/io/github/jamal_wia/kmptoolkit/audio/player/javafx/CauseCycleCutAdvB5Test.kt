package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * Adversarial round 5, unit B, character hostile-engine (a cyclic cause chain, found by mutant M17: the identity check
 * of the rebuild removed): where a chain loops back to a throwable already visited, the rebuild stops THERE.
 *
 * Sentence checked (`withoutVideoTypes` KDoc): "A chain longer than the cap or one that loops back to a throwable already
 * visited is no longer rebuilt there: the link at the cut is kept as it is when nothing below it is a video type, and
 * replaced by a plain exception without a cause when something is, so a video type never survives the cut."
 */
class CauseCycleCutAdvB5Test {

    private fun links(start: Throwable): List<Throwable> {
        val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
        val out: MutableList<Throwable> = mutableListOf()
        var current: Throwable? = start
        while (current != null && seen.add(current)) {
            out += current
            current = current.cause
        }
        return out
    }

    @Test
    fun `a plain cycle comes back as the same instance`() {
        val a = IllegalStateException("a")
        val b = IllegalArgumentException("b")
        a.initCause(b)
        b.initCause(a)
        assertSame(a, withoutVideoTypes(a))
    }

    @Test
    fun `a cycle through a video type is cut at the first link that loops back`() {
        val plain = IllegalStateException("plain")
        val video: Throwable = VideoPlayerReleasedException()
        plain.initCause(video)
        video.initCause(plain)
        val result: Throwable = withoutVideoTypes(plain)
        val chain: List<Throwable> = links(result)
        assertFalse(chain.any { it.javaClass.name.startsWith("io.github.jamal_wia.kmptoolkit.video") }, "a video type survived: $chain")
        assertEquals(3, chain.size, "the rebuild went past the first loop-back: ${chain.map { it.message }}")
        assertNull(chain.last().cause, "the link at the cut keeps no cause")
    }
}
