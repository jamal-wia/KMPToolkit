package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RingListTest {

    private fun ring(id: String, snooze: Boolean = true): Ring =
        Ring(alarm(id), if (snooze) presentation() else presentation(snooze = null))

    @Test
    fun theNewestRingOwnsTheSoundAndPassesItOnWhenItEnds() {
        val list: RingList = RingList().started(ring("a")).started(ring("b")).started(ring("c"))

        assertEquals("c", list.soundOwner?.id)
        assertEquals("b", list.ended("c").soundOwner?.id)
        assertEquals("c", list.ended("a").soundOwner?.id)
        assertNull(list.ended("a").ended("b").ended("c").soundOwner)
    }

    @Test
    fun theSameIdAgainIsOneRingInItsPlaceWithTheNewData() {
        val updated: Ring = ring("a", snooze = false)

        val list: RingList = RingList().started(ring("a")).started(ring("b")).started(updated)

        assertEquals(listOf(updated, ring("b")), list.rings)
    }

    @Test
    fun aRingWithoutSoundOrVibrationTakesNeitherFromAnOlderOne() {
        val silent: Ring = ring("b").copy(behaviour = RingBehaviour(sounds = false))
        val still: Ring = ring("c").copy(behaviour = RingBehaviour(vibrates = false))

        val list: RingList = RingList().started(ring("a")).started(silent)
        assertEquals("a", list.soundOwner?.id)
        assertEquals("b", list.vibrationOwner?.id)
        assertEquals("c", list.started(still).soundOwner?.id)
        assertEquals("b", list.started(still).vibrationOwner?.id)
        assertNull(RingList().started(silent).soundOwner)
    }

    @Test
    fun endingAnIdThatDoesNotRingChangesNothing() {
        val list: RingList = RingList().started(ring("a"))

        assertEquals(list, list.ended("b"))
    }
}
