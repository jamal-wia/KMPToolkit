package io.github.jamal_wia.kmptoolkit.scheduler

/**
 * Outcome of one [AlarmScheduler.schedule] call.
 *
 * Scheduling an exact alarm is a request the OS is free to downgrade or refuse, and the caller is
 * the only one who knows whether a downgrade is acceptable — a medication reminder is not a
 * newsletter. So this type never hides a degradation behind a `Boolean`: the cases are
 * "armed exactly", "armed, but the OS may deliver it late", "armed as an alarm clock", "asked for an
 * alarm clock, armed something else", and "not armed at all", and the degraded ones carry a typed
 * reason. [Armed] is the common type of every case in which something will fire.
 *
 * Nothing here is meant to be shown to a user. Map it to your own copy if you surface it.
 */
public sealed interface AlarmScheduleResult {

    /** Something is armed. */
    public sealed interface Armed : AlarmScheduleResult

    /** What a [AlarmDelivery.Standard] alarm can be armed as: [Exact] or [Inexact]. */
    public sealed interface StandardArmed : Armed

    /**
     * The alarm is armed for the exact instant requested.
     *
     * On Android that means `AlarmManager.setExactAndAllowWhileIdle` accepted it — it fires at the
     * requested time even in Doze. On iOS it means `UNUserNotificationCenter` accepted the pending
     * request; see `05-platform-notes.md` for what "exact" does and does not guarantee there.
     */
    public data object Exact : StandardArmed

    /**
     * The alarm **is** armed, but only inexactly — the OS may deliver it late, typically by
     * minutes rather than hours.
     *
     * This is the graceful degradation path: the alarm was still scheduled, so a caller that can
     * live with drift needs to do nothing. A caller that cannot should treat this as a failure,
     * cancel the alarm, and ask the user to grant exact-alarm permission.
     */
    public data class Inexact(val reason: InexactReason) : StandardArmed

    /** The alarm is armed as an alarm clock, as [AlarmDelivery.AlarmClock] asked. */
    public data object AlarmClock : Armed

    /**
     * An alarm clock was asked for and could not be armed; [armed] was armed instead, because the
     * alarm's [AlarmDelivery.AlarmClock.whenUnavailable] is [AlarmClockFallback.Standard].
     */
    public data class FellBack(
        val reason: AlarmClockUnavailable,
        val armed: StandardArmed,
    ) : Armed

    /**
     * The alarm of this call is **not** armed, and nothing new will fire. An alarm armed earlier under
     * the same id is generally left as it was; see [AlarmScheduler.schedule].
     */
    public data class Failed(val reason: AlarmFailure) : AlarmScheduleResult
}

/** Why an alarm could only be armed inexactly. Android-only today; iOS never reports it. */
public enum class InexactReason {

    /**
     * The app does not hold `SCHEDULE_EXACT_ALARM` / `USE_EXACT_ALARM` (Android 12+), so exact
     * scheduling was never attempted. Either the permission is not declared in the consuming app's
     * manifest at all, or the user has not granted it in "Alarms & reminders".
     */
    EXACT_ALARM_PERMISSION_MISSING,

    /**
     * The permission was held when the scheduler checked and gone by the time it armed the alarm —
     * the OS rejected the exact call. Android 12+ lets the user revoke this permission at any
     * moment, so the check-then-act gap is real and cannot be closed by the caller.
     */
    EXACT_ALARM_PERMISSION_REVOKED,
}

/** Why an alarm could not be armed at all. */
public sealed interface AlarmFailure {

    /**
     * The OS refuses to show notifications for this app, so a pre-scheduled local notification
     * would be silently discarded. iOS only: the user denied (or has not been asked for)
     * notification authorization.
     */
    public data object NotificationPermissionDenied : AlarmFailure

    /**
     * The platform scheduling service could not be obtained at all — `ALARM_SERVICE` returned
     * nothing on Android. Not expected on a healthy device; treat it as unrecoverable.
     */
    public data object SchedulerUnavailable : AlarmFailure

    /**
     * The platform rejected the request for some other reason — for example iOS's cap of 64
     * pending local notifications per app (checked before adding, since iOS drops the excess
     * silently).
     *
     * @param message a diagnostic for logs and bug reports: the platform's own text if it supplied
     *   one or, where the library itself refuses (the iOS pending cap, or an Android id whose four
     *   PendingIntent slots are all occupied), a fixed English description from this library. Not
     *   localized, never to be shown to a user, and not a stable value to match on.
     */
    public data class PlatformError(val message: String?) : AlarmFailure

    /**
     * An alarm clock was asked for with [AlarmClockFallback.Fail] and could not be armed. Nothing was
     * changed: an alarm already armed under the id stays as it was, subject to what the platform does
     * to it (revoking Android's exact-alarm access deletes the app's exact alarms).
     */
    public data class AlarmClockNotAvailable(val reason: AlarmClockUnavailable) : AlarmFailure
}
