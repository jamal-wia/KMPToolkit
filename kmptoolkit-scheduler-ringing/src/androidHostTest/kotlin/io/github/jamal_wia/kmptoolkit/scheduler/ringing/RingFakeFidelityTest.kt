package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmFailure
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmNotification
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduleResult
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.testing.FakeAlarmRinging
import io.github.jamal_wia.kmptoolkit.scheduler.testing.RecordingAlarmScheduler
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** One script through [RingCore] and [FakeAlarmRinging]: the fake must end up where the core does. */
class RingFakeFidelityTest {

    private class Failing(val recording: RecordingAlarmScheduler) : AlarmScheduler by recording {
        var cancelThrows: Boolean = false

        override suspend fun cancel(id: String) {
            check(!cancelThrows) { "refused" }
            recording.cancel(id)
        }

        override suspend fun cancelAll(ids: Collection<String>) {
            check(!cancelThrows) { "refused" }
            recording.cancelAll(ids)
        }
    }

    private val ids: List<String> = listOf("a", "b", "once")

    private val presentations = RingPresentationResolver { alarm: ScheduledAlarm ->
        RingPresentation(
            title = alarm.id,
            stopLabel = "Stop",
            snooze = if (alarm.id == "once") null else RingSnooze("Snooze", 9.minutes),
        )
    }

    private fun alarm(id: String, fireAt: Long): ScheduledAlarm = ScheduledAlarm(
        id = id,
        type = "wake-up",
        fireAtEpochMillis = fireAt,
        notification = AlarmNotification(title = "Up", body = "Now", channelId = "alarms"),
    )

    @Test
    fun theFakeFollowsTheCore() = runTest {
        for (seed in 0 until 200) run(seed)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.run(seed: Int) {
        val random = Random(seed)
        var now = 0L
        val snoozeIds = SnoozeIds()
        val coreScheduler = Failing(RecordingAlarmScheduler())
        val fakeScheduler = Failing(RecordingAlarmScheduler())
        val core = RingCore({ coreScheduler }, snoozeIds, backgroundScope, { now }, {}, { })
        val fake = FakeAlarmRinging(presentations, fakeScheduler, { now })
        val script: MutableList<String> = mutableListOf()

        fun coreSnoozes(): Map<String, ScheduledAlarm> = coreScheduler.recording.armed
            .filter { it.id.endsWith(SnoozeIds.DEFAULT_SUFFIX) }
            .map { snoozeIds.originalOf(it) }
            .associateBy { it.id }

        repeat(60) {
            now += 1_000L
            val id: String = ids.random(random)
            val op: Int = random.nextInt(6)
            val broken: Boolean = random.nextInt(4) == 0
            script += "$op $id $broken"
            val where = "seed $seed, script $script"
            when (op) {
                0 -> {
                    val fired: ScheduledAlarm = alarm(id, now)
                    coreScheduler.schedule(fired)
                    fakeScheduler.schedule(fired)
                    core.start(fired, presentations::presentationFor, { RingBehaviour() })
                    fake.fire(fired)
                }

                1 -> {
                    core.stop(id)
                    fake.stop(id)
                }

                2 -> {
                    coreScheduler.recording.resultFor = {
                        if (broken) AlarmScheduleResult.Failed(AlarmFailure.PlatformError("no"))
                        else AlarmScheduleResult.AlarmClock
                    }
                    fake.refuseSnooze = broken
                    val armed: Boolean = core.snooze(id) is SnoozeOutcome.Armed
                    coreScheduler.recording.resultFor = { AlarmScheduleResult.AlarmClock }
                    assertEquals(where, armed, fake.snooze(id))
                }

                3 -> {
                    coreScheduler.cancelThrows = broken
                    fakeScheduler.cancelThrows = broken
                    val coreThrew: Boolean = runCatching { core.cancel(id) }.isFailure
                    assertEquals(where, coreThrew, runCatching { fake.cancel(id) }.isFailure)
                    coreScheduler.cancelThrows = false
                    fakeScheduler.cancelThrows = false
                }

                else -> {
                    val snooze: ScheduledAlarm? =
                        coreScheduler.recording.armed.firstOrNull { it.id == snoozeIds.snoozeId(id) }
                    if (snooze != null) {
                        coreScheduler.recording.cancel(snooze.id) // delivered
                        core.start(snooze, presentations::presentationFor, { RingBehaviour() })
                    }
                    assertEquals(where, snooze != null, fake.fireSnooze(id))
                }
            }
            assertEquals(
                where,
                core.ringing.value.rings.map { it.alarm to it.presentation },
                fake.ringing.map { it.alarm to it.presentation },
            )
            assertEquals(where, coreSnoozes(), fake.snoozed)
            assertEquals(
                where,
                coreScheduler.recording.armed.filterNot { it.id.endsWith(SnoozeIds.DEFAULT_SUFFIX) },
                fakeScheduler.recording.armed,
            )
        }
    }
}
