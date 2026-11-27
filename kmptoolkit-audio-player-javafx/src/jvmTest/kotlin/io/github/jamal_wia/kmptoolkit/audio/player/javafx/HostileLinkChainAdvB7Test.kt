package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Adversarial round 7, unit B, character contract-lawyer (written to kill hand mutants that survived the whole package:
 * the identity sets of `withoutVideoTypes` and of `reachesVideoType` replaced by a `HashSet`).
 *
 * Sentences (`withoutVideoTypes` KDoc): "Returns failure unchanged when no throwable of its cause chain is a video type.
 * Otherwise a video throwable is replaced by an IllegalStateException that keeps its message and stack trace, and its
 * cause is cleaned the same way"; the chain is followed "by identity ... like Throwable.printStackTrace", and the
 * mapper "must not throw".
 */
class HostileLinkChainAdvB7Test {

    /** A link whose hash code cannot be asked: only identity may be used on it. */
    private class UnaskableLink(cause: Throwable?) : RuntimeException("unaskable", cause) {
        override fun hashCode(): Int = throw IllegalStateException("hashCode of a cause link was asked")
        override fun equals(other: Any?): Boolean = throw IllegalStateException("equals of a cause link was asked")
    }

    /** Links of a data-class exception: every instance is equal to every other, with one hash code. */
    private class EqualToAll(message: String, cause: Throwable?) : RuntimeException(message, cause) {
        override fun hashCode(): Int = 7
        override fun equals(other: Any?): Boolean = other is EqualToAll
    }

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

    private fun isVideo(t: Throwable): Boolean = t.javaClass.name.startsWith("io.github.jamal_wia.kmptoolkit.video")

    @Test
    fun `a failure that cannot be hashed is mapped without asking and its video cause is replaced`() {
        val video: Throwable = VideoPlayerReleasedException()
        val hostile = UnaskableLink(video)
        val mapped: Throwable = mapJavaFxFailure(hostile)
        val chain: List<Throwable> = links(mapped)
        assertEquals(2, chain.size, "the rebuilt chain: $chain")
        assertFalse(chain.any(::isVideo), "a video type survived: $chain")
        // control: the hostile link really sits in front of a video type, so the check can fail
        assertTrue(isVideo(links(hostile).last()), "control: the input chain ends in a video type")
    }

    @Test
    fun `an unaskable link behind the cut is checked by identity`() {
        val video: Throwable = VideoPlayerReleasedException()
        var tail: Throwable = UnaskableLink(video)
        repeat(16) { index: Int -> tail = IllegalStateException("plain $index", tail) }
        val mapped: Throwable = mapJavaFxFailure(tail)
        assertFalse(links(mapped).any(::isVideo), "a video type survived the cut")
        assertFalse(isVideo(mapped), "the result is a video type")
    }

    @Test
    fun `equal but distinct links are two links not a loop`() {
        val video: Throwable = VideoPlayerReleasedException()
        val inner = EqualToAll("inner", video)
        val outer = EqualToAll("outer", inner)
        val mapped: Throwable = mapJavaFxFailure(outer)
        val chain: List<Throwable> = links(mapped)
        assertEquals(3, chain.size, "an equal link was taken for a loop and the rebuild stopped: $chain")
        assertFalse(chain.any(::isVideo), "a video type survived: $chain")
        assertEquals<Class<*>>(IllegalStateException::class.java, chain.last().javaClass, "the video link keeps its place as a plain copy")
    }
}
