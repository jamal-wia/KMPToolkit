package io.github.jamal_wia.kmptoolkit.scheduler.testing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmNotification
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduleResult
import io.github.jamal_wia.kmptoolkit.scheduler.InexactReason
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

/** The two samples of the testing guide for RecordingAlarmScheduler, run as written. */
class RecordingAlarmSchedulerScaleAdversarialTest {

    private fun alarm(id: String, at: Long): ScheduledAlarm = ScheduledAlarm(id, "T", at, AlarmNotification("t", "b", "c"))

    @Test
    fun theTwoSamplesOfTheTestingGuideRunAsWritten() = runTest {
        val scheduler = RecordingAlarmScheduler()
        val reminders: List<String> = listOf("reminder-morning", "reminder-evening")
        reminders.forEach { scheduler.schedule(alarm(it, 1L)) }
        assertEquals(reminders, scheduler.armed.map { it.id })

        val degraded = RecordingAlarmScheduler(
            resultFor = { AlarmScheduleResult.Inexact(InexactReason.EXACT_ALARM_PERMISSION_MISSING) },
        )
        val result: AlarmScheduleResult = degraded.schedule(alarm("medication", 1L))
        assertEquals(AlarmScheduleResult.Inexact(InexactReason.EXACT_ALARM_PERMISSION_MISSING), result)
        assertEquals(1, degraded.armed.size, "an inexact alarm is armed")
    }
}
