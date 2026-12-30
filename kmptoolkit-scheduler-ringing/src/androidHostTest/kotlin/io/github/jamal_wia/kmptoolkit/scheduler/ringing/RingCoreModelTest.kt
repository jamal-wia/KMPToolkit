package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmFailure
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduleResult
import io.github.jamal_wia.kmptoolkit.scheduler.testing.RecordingAlarmScheduler
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Random arm, fire, stop, snooze, cancel and passing time, snoozes refused now and then, against a
 * model of what rings, in which order, who is heard, who vibrates, when each limit ends and what is
 * armed. Rings are silent, still or limited at random.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RingCoreModelTest {

    private val appIds: List<String> = listOf("a", "b", "c", "a#snooze-like")

    /** What the model knows of one ring. */
    private data class Expected(val fireAt: Long, val behaviour: RingBehaviour, val endsAt: Long?)

    @Test
    fun ringsAndArmedAlarmsFollowTheModel() = runTest {
        repeat(SEEDS) { seed -> walk(seed) }
    }

    private suspend fun TestScope.walk(seed: Int) {
        val random = Random(seed)
        val scheduler = RecordingAlarmScheduler()
        val timers = CoroutineScope(backgroundScope.coroutineContext + Job())
        val core = RingCore({ scheduler }, SnoozeIds(), timers, { currentTime }, {}, { throw it })
        val ringing: LinkedHashMap<String, Expected> = LinkedHashMap()
        val armed: MutableSet<String> = mutableSetOf()

        repeat(STEPS) { step ->
            val id: String = appIds.random(random)
            val snoozeId = "$id#snooze"
            val message = "seed $seed, step $step, id $id"
            when (random.nextInt(6)) {
                0 -> {
                    scheduler.resultFor = { AlarmScheduleResult.AlarmClock }
                    scheduler.schedule(alarm(id, fireAt = random.nextLong(1L, 3L)))
                    armed += id
                }

                1 -> {
                    // Fire anything armed: the system forgets it and it rings under the app's id.
                    val fired = scheduler.armed.randomOrNull(random)
                    if (fired != null) {
                        scheduler.cancel(fired.id)
                        armed -= fired.id
                        val behaviour: RingBehaviour = behaviour(random)
                        core.start(fired, { presentation() }, { behaviour })
                        val original: String = fired.id.removeSuffix("#snooze")
                        val old: Expected? = ringing[original]
                        ringing[original] = if (old != null && old.fireAt == fired.fireAtEpochMillis) {
                            // A repeated delivery: everything new but the limit that is running.
                            old.copy(behaviour = behaviour.copy(deadline = old.behaviour.deadline))
                        } else {
                            val endsAt: Long? = behaviour.deadline?.let { currentTime + it.after.inWholeMilliseconds }
                            Expected(fired.fireAtEpochMillis, behaviour, endsAt)
                        }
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

                4 -> {
                    core.cancel(id)
                    ringing -= id
                    armed -= setOf(id, snoozeId)
                }

                else -> {
                    scheduler.resultFor = { AlarmScheduleResult.AlarmClock }
                    advanceTimeBy(random.nextInt(1, 4).minutes)
                    runCurrent()
                    ringing.filterValues { it.endsAt != null && it.endsAt <= currentTime }.forEach { (ended, ring) ->
                        ringing -= ended
                        if (ring.behaviour.deadline?.action == RingDeadline.Action.Snooze) armed += "$ended#snooze"
                    }
                }
            }
            val rings: List<Ring> = core.ringing.value.rings
            assertEquals(ringing.keys.toList(), rings.map { it.id }, message)
            val heard: String? = ringing.entries.lastOrNull { it.value.behaviour.sounds }?.key
            val vibrating: String? = ringing.entries.lastOrNull { it.value.behaviour.vibrates }?.key
            assertEquals(heard, core.ringing.value.soundOwner?.id, message)
            assertEquals(vibrating, core.ringing.value.vibrationOwner?.id, message)
            assertEquals(armed, scheduler.armed.map { it.id }.toSet(), message)
        }
        timers.cancel()
    }

    private fun behaviour(random: Random): RingBehaviour = RingBehaviour(
        deadline = if (random.nextBoolean()) {
            null
        } else {
            RingDeadline(random.nextInt(1, 8).minutes, RingDeadline.Action.entries.random(random))
        },
        sounds = random.nextInt(4) != 0,
        vibrates = random.nextInt(4) != 0,
    )

    private companion object {
        const val SEEDS: Int = 200
        const val STEPS: Int = 200
    }
}
