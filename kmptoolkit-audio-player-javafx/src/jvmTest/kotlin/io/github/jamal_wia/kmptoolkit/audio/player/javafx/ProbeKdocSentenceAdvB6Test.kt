package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * The public sentence on `isJavaFxAudioPlayerAvailable()`: any failure of the runtime, an `Error` included, answers
 * `false`, except `OutOfMemoryError` and `StackOverflowError`, which propagate.
 */
class ProbeKdocSentenceAdvB6Test {

    @Test
    fun `an OutOfMemoryError of the runtime propagates`() {
        assertFailsWith<OutOfMemoryError> { answerProbe { throw OutOfMemoryError("heap") } }
    }

    @Test
    fun `a StackOverflowError of the runtime propagates`() {
        assertFailsWith<StackOverflowError> { answerProbe { throw StackOverflowError() } }
    }

    @Test
    fun `any other Error of the runtime is answered false`() {
        assertFalse(answerProbe { throw AssertionError("toolkit") })
        assertFalse(answerProbe { throw InternalError("vm") })
        assertFalse(answerProbe { throw NoClassDefFoundError("javafx/scene/media/Media") })
    }
}
