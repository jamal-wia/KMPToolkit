package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlinx.coroutines.flow.Flow

/**
 * Controls alarms that ring until they are stopped.
 *
 * Scheduling is not here: an app schedules an alarm through `AlarmScheduler` with
 * `AlarmDelivery.AlarmClock`, and this module makes it ring. An alarm is addressed by the id it was
 * scheduled under, also while it is snoozed.
 */
public interface AlarmRinging {

    /** Ends the ringing of [id]. A no-op if it is not ringing. A pending snooze stays armed. */
    public suspend fun stop(id: String)

    /**
     * Arms [id] to ring again after its snooze duration and ends the current ringing.
     *
     * @return `false` if [id] is not ringing, offers no snooze ([RingPresentation.snooze] is null),
     *   or the snooze could not be armed, the scheduler throwing included. In the last case the alarm
     *   keeps ringing.
     */
    public suspend fun snooze(id: String): Boolean

    /**
     * Removes everything of [id]: the armed alarm, a pending snooze and the ringing.
     *
     * To replace or edit an alarm that may be snoozed, call this first: `AlarmScheduler.cancel`
     * removes only the alarm itself.
     */
    public suspend fun cancel(id: String)

    /** Whether [id] rings now. On iOS this is known only while the app's process runs. */
    public fun isRinging(id: String): Flow<Boolean>

    /** What is missing for a full ring on this device; empty when nothing is. */
    public suspend fun readiness(): Set<RingingProblem>
}

/**
 * Supplies the texts and look of one alarm. The library has no text of its own.
 *
 * Android asks when the alarm fires, so the current language applies; iOS asks when the alarm is
 * scheduled.
 *
 * It may be called on any thread, not necessarily the main one. The alarm waits for it, so it must
 * return quickly, without network or other slow work. It must not throw: an alarm that cannot be
 * presented may not ring.
 */
public fun interface RingPresentationResolver {

    /**
     * How [alarm] is presented. [ScheduledAlarm.id] is the app's own id, also for a snoozed ring,
     * whose [ScheduledAlarm.fireAtEpochMillis] is the time of the snooze.
     */
    public fun presentationFor(alarm: ScheduledAlarm): RingPresentation
}
