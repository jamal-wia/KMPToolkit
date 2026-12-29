package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm

/** The intents that reach the ring service, the action receiver and the built-in screen. All are explicit. */
internal object RingIntents {

    const val ACTION_STOP: String = "kmptoolkit.ringing.STOP"
    const val ACTION_SNOOZE: String = "kmptoolkit.ringing.SNOOZE"
    const val ACTION_DISMISSED: String = "kmptoolkit.ringing.DISMISSED"

    /**
     * Which process wrote the intent. An intent of this process whose alarm no longer rings is about an
     * alarm that was ended; one of a dead process is all that is left of its ring.
     */
    const val PROCESS: String = "kmptoolkit_ringing_process"

    /** When the system takes a fallback notification away by itself; its dismissal is then the limit. */
    const val EXPIRES_AT: String = "kmptoolkit_ringing_expires_at"

    // Enough to show a notification when a restarted service finds no configuration.
    const val CHANNEL_ID: String = "kmptoolkit_ringing_channel_id"
    const val CHANNEL_NAME: String = "kmptoolkit_ringing_channel_name"
    const val NOTIFICATION_ID: String = "kmptoolkit_ringing_notification_id"
    const val SMALL_ICON: String = "kmptoolkit_ringing_small_icon"

    private const val SCREEN: String = "kmptoolkit_ringing_screen"

    private const val SCHEME: String = "kmptoolkit-ringing"

    /** [screen] is the ring's screen: a restarted service shows it before it can ask the app anything. */
    fun service(
        context: Context,
        alarm: ScheduledAlarm,
        process: String,
        config: AndroidAlarmRingingConfig,
        screen: PendingIntent?,
    ): Intent =
        RingAlarmCodec.write(Intent(context, AlarmRingService::class.java), alarm)
            .putExtra(PROCESS, process)
            .putExtra(CHANNEL_ID, config.channel.id)
            .putExtra(CHANNEL_NAME, config.channel.name)
            .putExtra(NOTIFICATION_ID, config.notificationId)
            .putExtra(SMALL_ICON, config.smallIcon)
            .putExtra(SCREEN, screen)

    fun action(
        context: Context,
        action: String,
        alarm: ScheduledAlarm,
        process: String,
        notificationId: Int,
        expiresAt: Long? = null,
    ): PendingIntent {
        val intent: Intent = RingAlarmCodec.write(Intent(context, RingActionReceiver::class.java), alarm)
            .setAction(action)
            .setData(data(alarm.id))
            .putExtra(PROCESS, process)
            .putExtra(NOTIFICATION_ID, notificationId)
        expiresAt?.let { intent.putExtra(EXPIRES_AT, it) }
        return PendingIntent.getBroadcast(
            context,
            alarm.id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** The screen [service] put into [intent], or null for none. */
    @Suppress("DEPRECATION") // The typed getter is broken on API 33.
    fun screenOf(intent: Intent): PendingIntent? = intent.getParcelableExtra(SCREEN)

    /** Opens the built-in screen on [alarm]. */
    fun screen(context: Context, alarm: ScheduledAlarm, notificationId: Int): PendingIntent {
        val intent: Intent = RingAlarmCodec.write(Intent(context, AlarmRingActivity::class.java), alarm)
            .setData(data(alarm.id))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(NOTIFICATION_ID, notificationId)
        return PendingIntent.getActivity(
            context,
            alarm.id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Extras do not tell two PendingIntents apart; the data does. Hex keeps any two ids apart. */
    private fun data(id: String): Uri = Uri.Builder().scheme(SCHEME).authority("alarm").appendPath(hex(id)).build()

    private fun hex(id: String): String = id.map { it.code.toString(16).padStart(4, '0') }.joinToString("")
}
