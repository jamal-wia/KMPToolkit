package io.github.jamal_wia.kmptoolkit.core.audio.ffm.win

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WinComThreadingTest {

    @Test
    fun aCallFromASingleThreadedApartmentIsMadeOnTheHostsThread() {
        val com = ComThread { true }
        val caller: Thread = Thread.currentThread()

        val first: Thread = com.run { Thread.currentThread() }

        assertNotEquals(caller, first)
        assertEquals(first, com.run { Thread.currentThread() })
        val error = assertFailsWith<DesktopAudioException> {
            com.run<Unit> { throw DesktopAudioException(DesktopAudioError.BUSY) }
        }
        assertEquals(DesktopAudioError.BUSY, error.error)
    }

    @Test
    fun anyOtherCallerMakesTheCallItself() {
        val caller: Thread = Thread.currentThread()

        assertEquals(caller, ComThread { false }.run { Thread.currentThread() })
    }

    @Test
    fun aLateCompletionWakesNobodyAndOnlyThenIsItsPlaceUsedAgain() {
        var made = 0
        val slots = ActivationSlots { ++made }
        var woken = 0

        val late: Int = slots.take()
        assertTrue(slots.abandon(late))
        val next: Int = slots.take()
        assertNotEquals(late, next)

        assertFalse(slots.completed(late) { woken++ })
        slots.recycle(late)

        assertEquals(0, woken)
        assertEquals(late, slots.take())
        assertEquals(2, made)
    }

    @Test
    fun aCompletionThatIsInCannotBeGivenUp() {
        val slots = ActivationSlots { Any() }
        var woken = 0
        val slot: Any = slots.take()

        assertTrue(slots.completed(slot) { woken++ })

        assertFalse(slots.abandon(slot))
        assertEquals(1, woken)
        slots.recycle(slot)
        assertEquals(slot, slots.take())
    }
}
