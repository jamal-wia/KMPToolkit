package io.github.jamal_wia.kmptoolkit.scheduler

/**
 * Arms and cancels exact-time, one-shot local alarms.
 *
 * Obtain one from the platform factory — `createAlarmScheduler(context, handlers, config, showIntentResolver)`
 * in `androidMain`, `createAlarmScheduler(soundResolver, config, alarmClockEngine)` in `iosMain` — and hold it wherever
 * you hold your other singletons. The factories differ because the two platforms genuinely need
 * different inputs; everything after construction is this one common interface.
 *
 * The scheduler keeps **no state of its own**: it does not remember which alarms it armed, does
 * not persist anything, and cannot enumerate or re-arm them. The list of alarms that ought to
 * exist belongs to the caller — see `docs/kmptoolkit-scheduler/01-overview.md`.
 *
 * Implementations are safe to call from any thread.
 */
public interface AlarmScheduler {

    /**
     * Arms [alarm], replacing any pending alarm with the same [ScheduledAlarm.id].
     *
     * Replacement is by id on both platforms, so calling this twice with one id replaces the first
     * alarm with the second, at the later call's time: duplicates never come from calling this
     * twice, only from platform refusals (below).
     *
     * On Android, if the platform refuses to cancel the replaced alarm, that alarm stays armed and
     * may still fire; the call still reports the new alarm, and the next successful `schedule` or a
     * [cancel] of the id retires it. Each such refusal leaves the replaced alarm holding one of the
     * id's four slots. After three replacements in a row whose cancel was refused, with no successful
     * `schedule` or [cancel] of the id in between, every slot is held, and this answers
     * [AlarmScheduleResult.Failed] with [AlarmFailure.PlatformError] without changing anything until
     * [cancel] is called for the id.
     *
     * A [ScheduledAlarm.fireAtEpochMillis] already in the past is legal and never throws: Android
     * fires such an alarm as soon as it is armed, iOS clamps the trigger to one second from now.
     *
     * @return what the OS actually granted — see [AlarmScheduleResult]. Never throws for a
     *   permission or platform refusal; those come back as [AlarmScheduleResult.Inexact] or
     *   [AlarmScheduleResult.Failed]. On iOS every refusal arrives from `UNUserNotificationCenter`
     *   as a value (the authorization status, the pending list, the `NSError` of the add) and is
     *   mapped to a result; on Android the `RuntimeException`s `AlarmManager` refuses with are.
     *   An exception that is not a refusal - one thrown by your [AlarmSoundResolver],
     *   `AlarmShowIntentResolver` or `AlarmClockEngine.schedule`, or a
     *   [kotlin.coroutines.cancellation.CancellationException] - is not turned into a result: it
     *   propagates, nothing new is armed, and the scheduler stays usable. One exception to that: on
     *   iOS a cancellation that lands after the new alarm was armed, while an alarm of the other kind
     *   is being removed, keeps the new alarm.
     */
    public suspend fun schedule(alarm: ScheduledAlarm): AlarmScheduleResult

    /**
     * Cancels the alarm with [id]. Cancelling an id that is not armed is a no-op, not an error —
     * neither platform can tell the two cases apart, so there is nothing truthful to report.
     *
     * Never throws for a platform refusal: on Android a `SecurityException` or `IllegalStateException`
     * from `AlarmManager` is caught and logged, and the alarm may then stay armed. A failed cancel is
     * not reported, because this call returns nothing.
     *
     * It only removes an alarm that has not fired yet. What a fired alarm left on screen stays: on iOS
     * the delivered notification stays in Notification Centre, on Android whatever your handler posted.
     */
    public suspend fun cancel(id: String)

    /**
     * Cancels every id in [ids]. An empty collection is a no-op.
     *
     * This cancels **exactly the ids passed**, not "everything this module ever scheduled":
     * Android's `AlarmManager` cannot enumerate its own alarms, and this module stores nothing. If
     * you want a clean slate, pass every id you know about.
     *
     * Like [cancel], it never throws for a platform refusal; a refusal on one id does not stop the
     * ids after it. Like [cancel], it removes only alarms that have not fired yet.
     */
    public suspend fun cancelAll(ids: Collection<String>)
}
