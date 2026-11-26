package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import platform.AVFoundation.AVPlayerTimeControlStatusPaused
import platform.AVFoundation.AVPlayerTimeControlStatusPlaying
import platform.AVFoundation.AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
import platform.AVFoundation.AVPlayerWaitingToMinimizeStallsReason
import platform.AVFoundation.AVPlayerWaitingWhileEvaluatingBufferingRateReason
import platform.Foundation.NSError

/** The pure translations from AVFoundation values to the engine contract, no media needed (PLAN 6.3). */
class AvPlayerMappingTest {

    @Test
    fun waitingToMinimizeStallsIsAStall() {
        assertTrue(
            isStalled(AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate, AVPlayerWaitingToMinimizeStallsReason)
        )
    }

    @Test
    fun waitingWithNoReasonIsAStall() {
        assertTrue(isStalled(AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate, null))
    }

    @Test
    fun waitingWhileEvaluatingTheBufferingRateIsNotAStall() {
        assertFalse(
            isStalled(
                AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate,
                AVPlayerWaitingWhileEvaluatingBufferingRateReason,
            )
        )
    }

    @Test
    fun playingAndPausedAreNeverStalledWhateverTheReason() {
        assertFalse(isStalled(AVPlayerTimeControlStatusPlaying, null))
        assertFalse(isStalled(AVPlayerTimeControlStatusPaused, null))
        assertFalse(isStalled(AVPlayerTimeControlStatusPaused, AVPlayerWaitingToMinimizeStallsReason))
        assertFalse(isStalled(AVPlayerTimeControlStatusPlaying, AVPlayerWaitingToMinimizeStallsReason))
        assertFalse(isStalled(AVPlayerTimeControlStatusPaused, AVPlayerWaitingWhileEvaluatingBufferingRateReason))
    }

    @Test
    fun anItemFailureNamesTheDomainTheCodeAndTheDescription() {
        val error: NSError = NSError.errorWithDomain("GrpDDomain", code = 42L, userInfo = null)

        val failure: IllegalStateException = itemFailure(error)

        val message: String = failure.message.orEmpty()
        assertTrue(message.startsWith("AVPlayerItem failed (GrpDDomain 42): "), message)
    }

    @Test
    fun anItemFailureWithoutAnErrorSaysUnknown() {
        assertEquals("AVPlayerItem failed: unknown error", itemFailure(null).message)
    }
}
