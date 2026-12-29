package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlinx.coroutines.launch

/**
 * The buttons and the dismissal of a ringing notification. A receiver and not the service, so that they
 * work for the fallback notification, which exists because the service may not run.
 */
internal class RingActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val alarm: ScheduledAlarm = RingAlarmCodec.read(intent) ?: return
        val action: String = intent.action ?: return
        val controller: RingController = RingingDispatch.current() ?: run {
            // The app no longer creates the ringing: all that can be done is to silence it.
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(alarm.id, intent.getIntExtra(RingIntents.NOTIFICATION_ID, 0))
            return
        }
        val process: String? = intent.getStringExtra(RingIntents.PROCESS)
        val expiresAt: Long? = intent.getLongExtra(RingIntents.EXPIRES_AT, 0L).takeIf { it > 0L }
        val pendingResult: PendingResult? = goAsync()
        controller.scope.launch {
            try {
                controller.onAction(action, alarm, process == controller.process, expiresAt)
            } finally {
                pendingResult?.finish()
            }
        }
    }
}
