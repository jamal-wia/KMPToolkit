package io.github.jamal_wia.kmptoolkit.files.testing

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Unit Q round 5 breaker (catalogue, plan row FT-1, the `nowMillis` knob). Contract (KDoc of [FakeFileAccess.nowMillis]):
 * "The wall clock of this file system in epoch milliseconds; starts at 0. Modification times come from it ... move it to age
 * files." A knob that can be set is set: a write of an earlier value than the current one takes effect, like a wall clock
 * stepped back by the user. Found as a surviving hand mutant (a monotonic setter passed every earlier test, which only moved
 * the clock forward).
 */
class FakeClockStepsBackQBreakerR5Test {

    @Test
    fun theClockFollowsEveryWriteIncludingAStepBackwards() {
        val fake = FakeFileAccess()
        assertEquals(0L, fake.nowMillis, "control: the clock starts at 0")
        fake.nowMillis = 10_000L
        fake.createFile("/d/later", ByteArray(1))
        assertEquals(10_000L, fake.metadata("/d/later")?.lastModifiedMillis, "control: the first mtime comes from the clock")

        fake.nowMillis = 5_000L
        assertEquals(5_000L, fake.nowMillis, "the clock refused to step backwards")
        fake.createFile("/d/earlier", ByteArray(1))
        assertEquals(5_000L, fake.metadata("/d/earlier")?.lastModifiedMillis, "a file made after the step back took the old, later time")

        fake.nowMillis = -1L
        assertEquals(-1L, fake.nowMillis, "a negative clock is still the clock that was set")
    }

    @Test
    fun theHardLinkKnobFollowsEveryWriteInBothDirections() {
        val fake = FakeFileAccess()
        assertEquals(true, fake.hardLinksSupported, "control: hard links are supported by default")
        fake.hardLinksSupported = false
        assertEquals(false, fake.hardLinksSupported)
        fake.hardLinksSupported = false
        assertEquals(false, fake.hardLinksSupported, "an equal write keeps the value")
        fake.hardLinksSupported = true
        assertEquals(true, fake.hardLinksSupported)
    }
}
