package io.github.jamal_wia.kmptoolkit.scheduler

/**
 * The iOS mechanism behind [AlarmDelivery.AlarmClock], passed to `createAlarmScheduler`. This module
 * has none of its own: implement it over the alarm API of your choice (AlarmKit, from Swift).
 *
 * **Contract for implementors.** The scheduler calls both functions while it holds its process-wide
 * lock, so they never overlap with each other and they must not call back into an [AlarmScheduler]
 * (that call would wait for the lock forever).
 *
 * - An alarm is identified by [ScheduledAlarm.id].
 * - Both functions finish promptly: they wait neither for the user nor for a lock of the app's own.
 *   While one runs, every other `schedule` and `cancel` waits, plain reminders included, and the
 *   removal cannot be cancelled.
 * - [cancel], and a replacement by [schedule], remove only what has not fired yet. An alarm that is
 *   alerting now, or was snoozed and waits to alert again, has fired and is left as it is, as
 *   [AlarmScheduler.cancel] leaves whatever a fired alarm left behind.
 * - Neither function throws for a platform refusal: [schedule] returns the reason, [cancel] swallows
 *   (and logs) it. An exception [cancel] throws all the same is logged and ignored by the scheduler.
 * - Neither shows a permission prompt.
 */
public interface AlarmClockEngine {

    /**
     * Arms [alarm], replacing an alarm this engine holds under the same id.
     *
     * A call that returns a reason, or that throws, cancellation included, must not leave the new
     * alarm armed; an alarm already armed under the id should be left as it was. If the engine learns
     * of the cancellation after the system accepted the alarm, it removes it before the exception
     * leaves.
     *
     * @return `null` on success, otherwise why nothing was armed.
     */
    public suspend fun schedule(alarm: ScheduledAlarm): AlarmClockUnavailable?

    /** Removes the not yet fired alarms with these ids. Ids the engine holds none for are ignored. */
    public suspend fun cancel(ids: List<String>)
}
