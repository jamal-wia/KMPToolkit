package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The clearing rule of the AVPlayer engine's pending seek (the audio copy of the video module's slot), no AVPlayer needed. */
class PendingSeekSlotTest {

    @Test
    fun nothingIsPendingBeforeASeekBegins() {
        assertNull(PendingSeekSlot().targetMs)
    }

    @Test
    fun theCompletionOfTheOnlySeekClearsIt() {
        val slot = PendingSeekSlot()
        val seek: PendingSeekSlot.Token = slot.begin(1_000L)
        assertEquals(1_000L, slot.targetMs)

        slot.complete(seek)

        assertNull(slot.targetMs)
    }

    @Test
    fun anInterruptedSeekToTheSamePositionDoesNotClearTheSeekThatInterruptedIt() {
        val slot = PendingSeekSlot()
        val first: PendingSeekSlot.Token = slot.begin(0L)
        val second: PendingSeekSlot.Token = slot.begin(0L)

        slot.complete(first)

        assertEquals(0L, slot.targetMs, "the second seek is still in flight")
        slot.complete(second)
        assertNull(slot.targetMs)
    }

    @Test
    fun anOlderCompletionArrivingLateDoesNotClearANewerSeekBackToAnEarlierPosition() {
        val slot = PendingSeekSlot()
        val first: PendingSeekSlot.Token = slot.begin(10_000L)
        val second: PendingSeekSlot.Token = slot.begin(20_000L)
        val third: PendingSeekSlot.Token = slot.begin(10_000L)

        slot.complete(first)
        slot.complete(second)

        assertEquals(10_000L, slot.targetMs)
        slot.complete(third)
        assertNull(slot.targetMs)
    }
}
