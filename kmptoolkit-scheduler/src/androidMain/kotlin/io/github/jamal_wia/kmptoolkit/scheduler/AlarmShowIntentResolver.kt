package io.github.jamal_wia.kmptoolkit.scheduler

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Supplies what opens when the user taps the system's "next alarm" for an alarm armed with
 * [AlarmDelivery.AlarmClock]: the screen that shows or edits the alarm.
 *
 * **Android only.** Called once per `schedule` of an alarm-clock alarm, on the calling coroutine,
 * before the scheduler takes its lock. An exception from it is your code's failure, not a platform
 * refusal, so it propagates out of `schedule` and nothing is armed or changed.
 */
public fun interface AlarmShowIntentResolver {

    /** The intent to open for [alarm], or `null` for none. Should be an immutable activity intent. */
    public fun showIntentFor(alarm: ScheduledAlarm): PendingIntent?
}

/** The default: the app's launcher activity, or `null` when the app has none. */
internal class LauncherShowIntentResolver(context: Context) : AlarmShowIntentResolver {

    private val appContext: Context = context.applicationContext

    override fun showIntentFor(alarm: ScheduledAlarm): PendingIntent? = try {
        appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)?.let { launch: Intent ->
            // No FLAG_UPDATE_CURRENT: a PendingIntent the app already holds for its launcher under
            // this request code is reused as it is, never rewritten.
            PendingIntent.getActivity(appContext, SHOW_REQUEST_CODE, launch, PendingIntent.FLAG_IMMUTABLE)
        }
    } catch (refusal: RuntimeException) {
        // The package manager or activity manager refusing (a restarting system server) costs the
        // alarm its "show" action, not the alarm.
        Log.w("KmpToolkitScheduler", "No show intent for the alarm clock.", refusal)
        null
    }

    private companion object {
        val SHOW_REQUEST_CODE: Int = "kmptoolkit_alarm_show".hashCode()
    }
}
