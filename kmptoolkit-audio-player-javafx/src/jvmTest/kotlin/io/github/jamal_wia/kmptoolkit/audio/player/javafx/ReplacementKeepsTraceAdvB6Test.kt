package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Adversarial round 6, unit B, character translation-equivalence (found by hand mutants Q3 and Q4, survivors of the whole
 * package: the copied stack trace and the kept message of the replacement): the guide's sentence "a cause that is one
 * is replaced by a plain `IllegalStateException` that keeps its message and stack trace".
 */
class ReplacementKeepsTraceAdvB6Test {

    // Distinct frames, so the original trace cannot equal the trace a copy gets where it is constructed.
    private fun makeVideoCause(): Throwable = VideoPlayerReleasedException()

    private fun makeOuter(cause: Throwable): Throwable = IllegalStateException("outer diagnostic", cause)

    @Test
    fun `a replaced video cause keeps its message and its stack trace`() {
        val video: Throwable = makeVideoCause()
        val mapped: Throwable = mapJavaFxFailure(makeOuter(video))

        val replacement: Throwable = checkNotNull(mapped.cause) { "the chain lost its cause: $mapped" }
        assertEquals("java.lang.IllegalStateException", replacement.javaClass.name, "the replacement is not a plain IllegalStateException")
        assertEquals(video.message, replacement.message, "the replacement lost the message")
        assertTrue(video.stackTrace.isNotEmpty(), "control: the original has a trace")
        assertEquals("makeVideoCause", video.stackTrace.first().methodName, "control: the original trace starts where it was built")
        assertEquals(video.stackTrace.toList(), replacement.stackTrace.toList(), "the replacement lost the stack trace")
    }

    @Test
    fun `a non video link over a video cause keeps its own stack trace and message`() {
        val outer: Throwable = makeOuter(makeVideoCause())
        val mapped: Throwable = mapJavaFxFailure(outer)

        assertEquals("makeOuter", outer.stackTrace.first().methodName, "control: the original trace starts where it was built")
        assertEquals(outer.stackTrace.toList(), mapped.stackTrace.toList(), "the rebuilt link lost its stack trace")
        assertNotEquals(null, mapped.message)
        assertTrue("outer diagnostic" in mapped.message.orEmpty(), "the rebuilt link lost its message: ${mapped.message}")
    }
}
