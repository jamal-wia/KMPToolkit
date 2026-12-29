package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build

/** Builds, posts and removes the notifications of ringing alarms. */
internal class RingNotifications(
    private val context: Context,
    private val config: AndroidAlarmRingingConfig,
    private val process: String,
) {

    private val manager: NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    /** Safe to repeat: Android keeps a channel as first created. */
    fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val silent = NotificationChannel(config.channel.id, config.channel.name, NotificationManager.IMPORTANCE_HIGH)
        silent.setSound(null, null)
        silent.enableVibration(false)
        silent.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        val loud = NotificationChannel(
            config.fallbackChannel.id,
            config.fallbackChannel.name,
            NotificationManager.IMPORTANCE_HIGH,
        )
        loud.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), RingAudio.attributes())
        loud.enableVibration(true)
        loud.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        manager.createNotificationChannel(silent)
        manager.createNotificationChannel(loud)
    }

    /** The notification of a ring the service plays. Only the newest one's [takesScreen]. */
    fun ringing(ring: Ring, takesScreen: Boolean): Notification {
        val builder: Notification.Builder = builder(config.channel.id, ring, takesScreen)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // Before channels only a sounding or vibrating notification is shown as a heads-up.
            @Suppress("DEPRECATION")
            builder.setVibrate(longArrayOf(0L))
        }
        return builder.build()
    }

    /** Posted when the service may not run: the system plays it, again and again, until answered. */
    fun postFallback(ring: Ring, expiresAt: Long?, now: Long) {
        val builder: Notification.Builder = builder(config.fallbackChannel.id, ring, takesScreen = true, expiresAt)
        // The process may be frozen by then, so the system has to take it away.
        if (expiresAt != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setTimeoutAfter((expiresAt - now).coerceAtLeast(1L))
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            @Suppress("DEPRECATION")
            builder.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), RingAudio.attributes())
            @Suppress("DEPRECATION")
            builder.setVibrate(RingVibrator.DEFAULT_TIMINGS)
        }
        val notification: Notification = builder.build()
        notification.flags = notification.flags or Notification.FLAG_INSISTENT
        post(ring.id, notification)
    }

    fun post(id: String, notification: Notification) {
        manager.notify(id, config.notificationId, notification)
    }

    fun cancel(id: String) {
        manager.cancel(id, config.notificationId)
    }

    private fun builder(
        channelId: String,
        ring: Ring,
        takesScreen: Boolean,
        expiresAt: Long? = null,
    ): Notification.Builder {
        val shown: RingPresentation = ring.presentation
        val builder: Notification.Builder = newBuilder(context, channelId)
            .setSmallIcon(config.smallIcon)
            .setContentTitle(shown.title)
            .setContentText(shown.body)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setWhen(ring.alarm.fireAtEpochMillis)
            .setShowWhen(true)
            .setOngoing(true)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            @Suppress("DEPRECATION")
            builder.setPriority(Notification.PRIORITY_MAX)
        }
        shown.tintArgb?.let { builder.setColor(it) }
        val screen: PendingIntent? = RingScreens.intentFor(context, ring.options.screen, ring.alarm, config.notificationId)
        if (screen != null && takesScreen) builder.setFullScreenIntent(screen, true)

        // Without a stop text there can be no button, so touching the notification has to stop it.
        if (shown.stopLabel.isBlank()) {
            val stop: PendingIntent = action(RingIntents.ACTION_STOP, ring, expiresAt)
            builder.setContentIntent(stop).setDeleteIntent(stop)
        } else {
            screen?.let { builder.setContentIntent(it) }
            builder.setDeleteIntent(action(RingIntents.ACTION_DISMISSED, ring, expiresAt))
            builder.addAction(button(shown.stopLabel, action(RingIntents.ACTION_STOP, ring)))
        }
        shown.snooze?.let { builder.addAction(button(it.label, action(RingIntents.ACTION_SNOOZE, ring))) }
        return builder
    }

    private fun action(action: String, ring: Ring, expiresAt: Long? = null): PendingIntent =
        RingIntents.action(context, action, ring.alarm, process, config.notificationId, expiresAt)

    private fun button(label: String, intent: PendingIntent): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(context, config.smallIcon), label, intent).build()

    companion object {
        fun newBuilder(context: Context, channelId: String): Notification.Builder {
            val builder: Notification.Builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, channelId)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            // Otherwise a service notification without buttons may be held back for some seconds.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }
            return builder
        }
    }
}
