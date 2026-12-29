package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmClockFallback
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmDelivery
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class SnoozeIdsTest {

    private val ids = SnoozeIds()

    @Test
    fun aSnoozeHasItsOwnIdAndLeadsBackToTheAlarm() {
        listOf("a", "a#snooze", "#snooze", "ü 1").forEach { id ->
            val original: ScheduledAlarm = alarm(id)

            val snooze: ScheduledAlarm = ids.snoozeOf(original, fireAtEpochMillis = 9_000L)

            assertNotEquals(id, snooze.id)
            assertEquals(ids.snoozeId(id), snooze.id)
            assertEquals(9_000L, snooze.fireAtEpochMillis)
            assertEquals(original.copy(fireAtEpochMillis = 9_000L), ids.originalOf(snooze))
        }
    }

    @Test
    fun snoozingASnoozedAlarmKeepsTheSameId() {
        val first: ScheduledAlarm = ids.snoozeOf(alarm("a"), 1L)

        val second: ScheduledAlarm = ids.snoozeOf(ids.originalOf(first), 2L)

        assertEquals(first.id, second.id)
    }

    @Test
    fun anAppIdEndingInTheSuffixIsNotASnooze() {
        val own: ScheduledAlarm = alarm("a#snooze")

        assertEquals(own, ids.originalOf(own))
    }

    @Test
    fun aSnoozeIsAlwaysAnAlarmClockAndKeepsItsFallback() {
        val fail = AlarmDelivery.AlarmClock(AlarmClockFallback.Fail)

        assertEquals(fail, ids.snoozeOf(alarm("a", delivery = fail), 1L).delivery)
        assertEquals(AlarmDelivery.AlarmClock(), ids.snoozeOf(alarm("a", AlarmDelivery.Standard), 1L).delivery)
    }

    @Test
    fun anEmptySuffixWouldOverwriteTheAlarmAndIsRefused() {
        assertFailsWith<IllegalArgumentException> { SnoozeIds("") }
    }
}
