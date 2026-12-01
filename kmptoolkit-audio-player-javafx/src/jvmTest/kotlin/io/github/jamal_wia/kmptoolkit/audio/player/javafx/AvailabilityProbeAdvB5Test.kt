package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Adjacent to R5-S4: the availability probe of the audio player never throws (KDoc "Never throws"). A runtime that fails
 * with an `Error` of its own is "not available"; the control is that an answer passes through unchanged, and the two
 * unrecoverable errors still propagate (so the guard is not a blanket swallow).
 */
class AvailabilityProbeAdvB5Test {

    @Test
    fun `an answer passes through unchanged`() {
        assertTrue(answerProbe { true })
        assertFalse(answerProbe { false })
    }

    @Test
    fun `an exception or an error of the runtime is reported as not available`() {
        assertFalse(answerProbe { throw IllegalStateException("no display") })
        assertFalse(answerProbe { throw AssertionError("toolkit assertion") })
        assertFalse(answerProbe { throw InternalError("internal error") })
        assertFalse(answerProbe { throw NoClassDefFoundError("missing class") })
    }

    @Test
    fun `an out of memory error still propagates`() {
        val oom = OutOfMemoryError("heap")
        val thrown = assertFailsWith<OutOfMemoryError> { answerProbe { throw oom } }
        assertEquals("heap", thrown.message)
    }
}
