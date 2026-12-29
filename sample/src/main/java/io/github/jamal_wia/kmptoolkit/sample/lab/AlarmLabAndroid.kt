package io.github.jamal_wia.kmptoolkit.sample.lab

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import io.github.jamal_wia.kmptoolkit.sample.R
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import io.github.jamal_wia.kmptoolkit.scheduler.createAlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AlarmRingingEvent
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AndroidAlarmRinging
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AndroidAlarmRingingConfig
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AndroidRingOptions
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingChannel
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingLimit
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingLimitAction
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingScreen
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingSound
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingVibration
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.createAlarmRinging
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The options of the alarm screen that only Android has. */
internal val ANDROID_ALARM_FLAGS: List<String> =
    listOf("limit-stop-30s", "limit-snooze-30s", "silent", "broken-sound", "fade-in-20s", "no-vibration", "no-screen")

/**
 * The scheduler and the ringing of the sample, built in `Application.onCreate`.
 *
 * The sample keeps no list of its alarms, so a reboot drops them. A real app stores them and schedules them again: see
 * "Android: after a reboot" in docs/kmptoolkit-scheduler-ringing/03-guide.md.
 */
internal class AlarmLabAndroid(application: Application) {

    private val preferences: SharedPreferences =
        application.getSharedPreferences("alarm-lab", Context.MODE_PRIVATE)

    private val log: AlarmLabLog = AlarmLabLog(preferences.getString(LOG_KEY, "").orEmpty()) { text: String ->
        preferences.edit().putString(LOG_KEY, text).apply()
    }

    private val scheduler: AlarmScheduler

    private val ringing: AndroidAlarmRinging = createAlarmRinging(
        context = application,
        scheduler = { scheduler },
        config = AndroidAlarmRingingConfig(
            channel = RingChannel(id = "lab-ringing", name = "Alarm ringing"),
            fallbackChannel = RingChannel(id = "lab-ringing-fallback", name = "Alarm ringing (fallback)"),
            notificationId = 4100,
            smallIcon = R.drawable.ic_launcher_foreground,
        ),
        presentation = { alarm: ScheduledAlarm ->
            val flags: Set<String> = labFlags(alarm)
            labPresentation(alarm.id, flags, androidOptions(flags))
        },
        listener = { event: AlarmRingingEvent -> log.add(describe(event)) },
    )

    val lab: AlarmLab

    init {
        scheduler = createAlarmScheduler(
            context = application,
            handlers = listOf(ringing.handler(type = LAB_ALARM_TYPE)),
            showIntentResolver = { armed: ScheduledAlarm ->
                log.add("next alarm intent for ${ringing.originalOf(armed).id}")
                PendingIntent.getActivity(
                    application,
                    0,
                    Intent(application, AlarmLabActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    PendingIntent.FLAG_IMMUTABLE,
                )
            },
        )
        lab = AlarmLab(scheduler, ringing, log)
    }
}

private fun androidOptions(flags: Set<String>): AndroidRingOptions = AndroidRingOptions(
    sound = when {
        "silent" in flags -> RingSound.Silent
        "broken-sound" in flags -> RingSound.FromUri(Uri.parse("content://lab.missing/sound"))
        else -> RingSound.SystemAlarm
    },
    fadeIn = if ("fade-in-20s" in flags) 20.seconds else Duration.ZERO,
    vibration = if ("no-vibration" in flags) RingVibration.None else RingVibration.Default,
    screen = if ("no-screen" in flags) RingScreen.None else RingScreen.BuiltIn,
    limit = when {
        "limit-snooze-30s" in flags -> RingLimit(30.seconds, RingLimitAction.Snooze)
        "limit-stop-30s" in flags -> RingLimit(30.seconds)
        else -> null
    },
)

private const val LOG_KEY: String = "events"
private const val EVENT_LENGTH: Int = 200

/** `Snoozed` starts with the whole armed alarm, which would push what matters out of the line. */
private fun describe(event: AlarmRingingEvent): String = if (event is AlarmRingingEvent.Snoozed) {
    "Snoozed(id=${event.id}, untilEpochMillis=${event.untilEpochMillis}, result=${event.result})"
} else {
    "$event".take(EVENT_LENGTH)
}
