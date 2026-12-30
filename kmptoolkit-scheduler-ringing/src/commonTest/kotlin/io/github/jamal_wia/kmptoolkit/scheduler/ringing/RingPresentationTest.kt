package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds

class RingPresentationTest {

    @Test
    fun aPresentationOffersNothingExtraByDefault() {
        val presentation = RingPresentation(title = "t", stopLabel = "s")

        assertNull(presentation.body)
        assertNull(presentation.snooze)
        assertNull(presentation.tintArgb)
        assertNull(presentation.soundFileName)
        assertNull(presentation.platform)
    }

    @Test
    fun aSnoozeNeedsAPositiveFiniteDuration() {
        listOf(Duration.ZERO, -(1.minutes), Duration.INFINITE).forEach { duration ->
            assertFailsWith<IllegalArgumentException>("$duration") { RingSnooze("s", duration) }
        }
        assertEquals(1.nanoseconds, RingSnooze("s", 1.nanoseconds).duration)
    }
}
