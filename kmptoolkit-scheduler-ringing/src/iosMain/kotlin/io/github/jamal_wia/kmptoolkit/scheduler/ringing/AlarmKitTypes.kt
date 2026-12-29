package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import kotlin.time.Duration

/** The app's AlarmKit authorization. */
public enum class AlarmKitAuthorization {
    /** The iOS version has no AlarmKit (before 26). */
    Unsupported,

    /** The user has not been asked. Scheduling does not ask: call [IosAlarmRinging.requestAuthorization]. */
    NotDetermined,

    /** The user refused. iOS does not ask again. */
    Denied,

    /** The app may schedule alarms. */
    Authorized,
}

/**
 * An alarm of the full AlarmKit set, for [IosAlarmRinging.schedule].
 *
 * @param id the app's id. It names the alarm in every call of [AlarmRinging], and replaces an alarm of
 *   the same id however it was scheduled. Must not be blank.
 * @param schedule when it alerts; null is a timer, which needs [AlarmKitCountdown.preAlert].
 * @param presentation how it looks; its [RingPresentation.platform] may be [AlarmKitOptions].
 * @param metadata handed to the app's widget extension as `KMPTAlarmMetadata.values`, together with
 *   [id] under `kmptoolkit_alarm_id`, which overrides an entry of that name.
 * @throws IllegalArgumentException for a blank id, or a timer without a pre-alert countdown.
 */
public data class AlarmKitAlarm(
    val id: String,
    val schedule: AlarmKitSchedule?,
    val presentation: RingPresentation,
    val metadata: Map<String, String> = emptyMap(),
) {
    init {
        require(id.isNotBlank()) { "AlarmKitAlarm.id must not be blank." }
        require(schedule != null || (presentation.platform as? AlarmKitOptions)?.countdown?.preAlert != null) {
            "An AlarmKitAlarm without a schedule is a timer and needs AlarmKitCountdown.preAlert."
        }
    }
}

/**
 * When an [AlarmKitAlarm] is due. It is the time AlarmKit alerts at; with a pre-alert countdown
 * ([AlarmKitCountdown.preAlert]) it is the time AlarmKit starts counting down, and the alert follows.
 */
public sealed interface AlarmKitSchedule {

    /** Once, at this instant. An instant that has passed is moved to one second from now. */
    public data class Fixed(val epochMillis: Long) : AlarmKitSchedule

    /**
     * At this time of day, following the device's time zone.
     *
     * @param hour 0..23.
     * @param minute 0..59.
     * @param weekdays the days it repeats on every week; empty alerts once, at the next such time.
     * @throws IllegalArgumentException for an hour or minute out of range.
     */
    public data class Daytime(
        val hour: Int,
        val minute: Int,
        val weekdays: Set<AlarmKitWeekday> = emptySet(),
    ) : AlarmKitSchedule {
        init {
            require(hour in 0..23) { "Daytime.hour must be in 0..23, was $hour." }
            require(minute in 0..59) { "Daytime.minute must be in 0..59, was $minute." }
        }
    }
}

/** A day of the week of a repeating alarm. */
public enum class AlarmKitWeekday { Monday, Tuesday, Wednesday, Thursday, Friday, Saturday, Sunday }

/**
 * What only AlarmKit can do, as [RingPresentation.platform].
 *
 * @param localizedTitle a string-catalog key shown instead of [RingPresentation.title], resolved by the
 *   system when the alarm is shown.
 * @param countdown a countdown before the alert and the texts of countdowns, the snooze's included.
 * @param customButton a second button that runs the app's own intent. It takes the place of the snooze
 *   button; [RingPresentation.snooze] keeps its duration, so [AlarmRinging.snooze] still works, and the
 *   widget extension is then needed.
 * @param stopIntent an `AppIntents.LiveActivityIntent` made in the app's Swift, performed when the
 *   alarm is stopped from the system UI. Not every dismissal runs it.
 *
 * Scheduling throws `IllegalArgumentException` for an intent that is not a `LiveActivityIntent`.
 */
@OptIn(ToolkitInheritanceApi::class)
public data class AlarmKitOptions(
    val localizedTitle: AlarmKitLocalizedText? = null,
    val countdown: AlarmKitCountdown? = null,
    val customButton: AlarmKitCustomButton? = null,
    val stopIntent: Any? = null,
) : RingPlatformOptions

/** A string-catalog key of the app, with its table when it is not `Localizable`. */
public data class AlarmKitLocalizedText(
    val key: String,
    val table: String? = null,
)

/**
 * The countdown of an alarm. Showing one needs a widget extension in the app.
 *
 * @param title shown while counting down.
 * @param preAlert how long it counts down before alerting; null alerts without one. Positive and finite.
 *   Only [IosAlarmRinging.schedule] uses it: an `AlarmScheduler` alarm alerts at its fire time.
 * @param pause the pause and resume buttons; null offers neither.
 * @throws IllegalArgumentException for a [preAlert] that is not positive and finite.
 */
public data class AlarmKitCountdown(
    val title: String,
    val preAlert: Duration? = null,
    val pause: AlarmKitPause? = null,
) {
    init {
        require(preAlert == null || (preAlert.isPositive() && preAlert.isFinite())) {
            "AlarmKitCountdown.preAlert must be positive and finite, was $preAlert."
        }
    }
}

/** Texts of pausing a countdown: its button, the title while paused and the button that resumes. */
public data class AlarmKitPause(
    val pauseLabel: String,
    val pausedTitle: String,
    val resumeLabel: String,
)

/**
 * A second button of the alert that runs the app's intent.
 *
 * @param label the button's text.
 * @param systemImageName the SF Symbol of the button.
 * @param intent an `AppIntents.LiveActivityIntent` made in the app's Swift.
 */
public data class AlarmKitCustomButton(
    val label: String,
    val systemImageName: String,
    val intent: Any,
)

/** The state AlarmKit reports for an alarm. */
public enum class AlarmKitState {
    Scheduled,

    /** Counting down, before the alert or after a snooze. */
    Countdown,
    Paused,
    Alerting,
}

/**
 * One alarm the system holds for the app. [uuid] is in the upper-case form of [alarmKitIdentifier],
 * which is how an app finds its own id again.
 */
public data class AlarmKitAlarmState(
    val uuid: String,
    val state: AlarmKitState,
)
