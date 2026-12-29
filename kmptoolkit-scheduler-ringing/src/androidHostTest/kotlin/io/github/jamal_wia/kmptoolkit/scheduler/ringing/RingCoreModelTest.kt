package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmFailure
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduleResult
import io.github.jamal_wia.kmptoolkit.scheduler.testing.RecordingAlarmScheduler
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Random arm, fire, stop, snooze and cancel, snoozes refused now and then, against a model of what
 * rings, in which order, and what is armed.
 */
class RingCoreModelTest {

    private val appIds: List<String> = listOf("a", "b", "c", "a#snooze-like")

    @Test
    fun ringsAndArmedAlarmsFollowTheModel() = runTest {
        repeat(SEEDS) { seed -> walk(seed) }
    }

    private suspend fun TestScope.walk(seed: Int) {
        val random = Random(seed)
        val scheduler = RecordingAlarmScheduler()
        val core = RingCore({ scheduler }, SnoozeIds(), backgroundScope, { 0L }, {})
        val ringing: MutableList<String> = mutableListOf()
        val armed: MutableSet<String> = mutableSetOf()

        repeat(STEPS) { step ->
            val id: String = appIds.random(random)
            val snoozeId = "$id#snooze"
            val message = "seed $seed, step $step, id $id"
            when (random.nextInt(5)) {
                0 -> {
                    scheduler.resultFor = { AlarmScheduleResult.AlarmClock }
                    scheduler.schedule(alarm(id))
                    armed += id
                }

                1 -> {
                    // Fire anything armed: the system forgets it and it rings under the app's id.
                    val fired = scheduler.armed.randomOrNull(random)
                    if (fired != null) {
                        scheduler.cancel(fired.id)
                        armed -= fired.id
                        core.start(fired, { presentation() }, { null })
                        val original: String = fired.id.removeSuffix("#snooze")
                        if (original !in ringing) ringing += original
                    }
                }

                2 -> {
                    core.stop(id)
                    ringing -= id
                }

                3 -> {
                    val refused: Boolean = random.nextInt(4) == 0
                    scheduler.resultFor = {
                        if (refused) AlarmScheduleResult.Failed(AlarmFailure.SchedulerUnavailable)
                        else AlarmScheduleResult.AlarmClock
                    }
                    val wasRinging: Boolean = id in ringing
                    core.snooze(id)
                    if (wasRinging && !refused) {
                        ringing -= id
                        armed += snoozeId
                    }
                }

                else -> {
                    core.cancel(id)
                    ringing -= id
                    armed -= setOf(id, snoozeId)
                }
            }
            assertEquals(ringing, core.ringing.value.rings.map { it.id }, message)
            assertEquals(ringing.lastOrNull(), core.ringing.value.soundOwner?.id, message)
            assertEquals(armed, scheduler.armed.map { it.id }.toSet(), message)
        }
    }

    private companion object {
        const val SEEDS: Int = 200
        const val STEPS: Int = 200
    }
}
