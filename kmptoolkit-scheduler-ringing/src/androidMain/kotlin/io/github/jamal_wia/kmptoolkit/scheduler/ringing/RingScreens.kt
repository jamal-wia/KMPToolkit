package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.app.PendingIntent
import android.content.Context
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm

/** What takes over the screen for an alarm. */
internal object RingScreens {

    /**
     * The activity intent of [screen], or null for the notification alone. The built-in screen plugs in
     * at its branch: an intent for its activity, carrying [alarm] through [RingAlarmCodec].
     */
    @Suppress("UNUSED_PARAMETER")
    fun intentFor(context: Context, screen: RingScreen, alarm: ScheduledAlarm): PendingIntent? = when (screen) {
        is RingScreen.Custom -> screen.intent
        RingScreen.BuiltIn, RingScreen.None -> null
    }
}
