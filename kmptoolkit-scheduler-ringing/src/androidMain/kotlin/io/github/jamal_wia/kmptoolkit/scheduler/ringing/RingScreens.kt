package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.app.PendingIntent
import android.content.Context
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm

/** What takes over the screen for an alarm. */
internal object RingScreens {

    /** The activity intent of [screen] for [alarm], or null for the notification alone. */
    fun intentFor(context: Context, screen: RingScreen, alarm: ScheduledAlarm, notificationId: Int): PendingIntent? =
        when (screen) {
            is RingScreen.Custom -> screen.intent
            RingScreen.BuiltIn -> RingIntents.screen(context, alarm, notificationId)
            RingScreen.None -> null
        }
}
