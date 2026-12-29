package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Keeps the process in the foreground while alarms ring, and makes [RingCore]'s list audible and
 * visible: one sound and one vibration, each from the newest alarm that has one, and a notification per
 * alarm, the oldest being the service's own. So each later alarm posts a notification that is new to the
 * system, which alone makes it open a full-screen intent.
 *
 * The system keeps the start intents and delivers them again to a restarted process. Whenever an alarm
 * ends while others ring, the service sends itself an intent per remaining one and releases the older
 * ones, so that a restart does not bring an ended alarm back.
 */
internal class AlarmRingService : Service() {

    private var session: Session? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller: RingController? = RingingDispatch.current()
        val fired: ScheduledAlarm? = intent?.let(RingAlarmCodec::read)
        if (controller == null || intent == null || fired == null) {
            // A foreground start must be answered, also when there is nothing to ring.
            intent?.let { showPlaceholder(it) }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val current: Session = session?.takeIf { it.controller === controller }
            ?: run {
                session?.close()
                Session(controller).also { session = it }
            }
        val ofThisProcess: Boolean = intent.getStringExtra(RingIntents.PROCESS) == controller.process
        return current.command(fired, ofThisProcess, RingIntents.screenOf(intent), startId)
    }

    override fun onDestroy() {
        session?.close()
        session = null
    }

    private fun showPlaceholder(intent: Intent) {
        val channelId: String = intent.getStringExtra(RingIntents.CHANNEL_ID) ?: return
        val notificationId: Int = intent.getIntExtra(RingIntents.NOTIFICATION_ID, 0)
        if (notificationId == 0) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name: String = intent.getStringExtra(RingIntents.CHANNEL_NAME) ?: return
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            // Never touch an existing channel: Android lets a lower importance overwrite a higher one.
            if (manager.getNotificationChannel(channelId) == null) {
                val channel = NotificationChannel(channelId, name, NotificationManager.IMPORTANCE_HIGH)
                channel.setSound(null, null)
                channel.enableVibration(false)
                manager.createNotificationChannel(channel)
            }
        }
        val notification: Notification = RingNotifications.newBuilder(this, channelId)
            .setSmallIcon(intent.getIntExtra(RingIntents.SMALL_ICON, 0))
            .build()
        try {
            toForeground(notificationId, notification)
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (exception: Exception) {
            Log.w("KMPToolkitRinging", exception)
        }
    }

    private fun toForeground(notificationId: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } else {
            startForeground(notificationId, notification)
        }
    }

    /** What one controller's rings have of the device. Main thread only. */
    private inner class Session(val controller: RingController) {

        private val scope = CoroutineScope(SupervisorJob() + controller.main)
        private val audio = RingAudio(this@AlarmRingService, controller.players, scope)
        private val vibrator = RingVibrator(this@AlarmRingService)
        private var wakeLock: PowerManager.WakeLock? = null

        private var lastStartId: Int = 0
        private var restoring: Int = 0
        private var observing: Boolean = false

        /** Start intents up to here are released once a newer one has arrived. */
        private var staleUpTo: Int? = null

        private var front: Shown? = null
        private var others: Map<String, Shown> = emptyMap()
        private var rung: Set<String> = emptySet()

        fun command(fired: ScheduledAlarm, ofThisProcess: Boolean, screen: PendingIntent?, startId: Int): Int {
            lastStartId = startId
            val alarm: ScheduledAlarm = controller.originalOf(fired)
            val rings: RingList = controller.core.ringing.value
            val restore: Boolean = !ofThisProcess && rings.find(alarm.id) == null
            // Nothing here may wait for the core: the system gives a foreground start a few seconds.
            val held: Ring? = rings.rings.firstOrNull()
            if (restore) controller.holdForStart()
            // An intent about an alarm already ended must open no screen.
            val ring: Ring = held ?: provisional(alarm, screen.takeIf { restore })
            val takesScreen: Boolean = held == null || held.id == rings.rings.last().id
            if (!foreground(ring, takesScreen, fired.takeIf { restore })) {
                controller.startReceived(alarm.id)
                return START_NOT_STICKY
            }
            front = held?.let { shown(it) }
            controller.serviceRunning.value = true
            controller.startReceived(alarm.id)
            staleUpTo?.let {
                if (startId > it) {
                    stopSelf(it)
                    staleUpTo = null
                }
            }
            if (restore) {
                restoring++
                val resumed: Job = controller.resume(fired)
                scope.launch {
                    try {
                        resumed.join()
                    } finally {
                        restoring--
                    }
                    controller.guarded { render() }
                }
            }
            if (!observing) {
                observing = true
                scope.launch {
                    combine(controller.core.ringing, controller.reposts) { _, _ -> }
                        .collect { controller.guarded { render() } }
                }
            }
            try {
                render()
            } catch (exception: Exception) {
                controller.log(exception)
            }
            // An intent of an alarm ended while it was on its way would stay with the system otherwise.
            val current: RingList = controller.core.ringing.value
            if (ofThisProcess && current.rings.isNotEmpty() && current.find(alarm.id) == null) resend(current)
            return START_REDELIVER_INTENT
        }

        /**
         * Shows [ring] as the service's own notification. A refusal ends the session, and every ring,
         * [orphan] resumed first, gets a fallback notification instead.
         */
        private fun foreground(ring: Ring, takesScreen: Boolean, orphan: ScheduledAlarm? = null): Boolean = try {
            toForeground(controller.config.notificationId, controller.notifications.ringing(ring, takesScreen))
            true
        } catch (exception: Exception) {
            controller.log(exception)
            quit()
            // Awake until the fallback is posted, which releases it.
            controller.holdForStart()
            controller.scope.launch {
                controller.guarded {
                    orphan?.let { controller.restore(it) }
                    controller.fallBackAll()
                }
            }
            false
        }

        /** Makes the device match the core. It reads the latest state, so a late call does no harm. */
        private fun render() {
            if (session !== this) return
            val list: RingList = controller.core.ringing.value
            val newest: Ring? = list.rings.lastOrNull()
            if (newest == null) {
                if (restoring == 0) {
                    quit()
                    controller.settleAfterQuit()
                }
                return
            }
            holdAwake()
            controller.releaseStart()
            val oldest: Ring = list.rings.first()
            val later: List<Ring> = list.rings.drop(1)
            val shownLater: Map<String, Shown> = later.associate { it.id to shown(it) }

            // A fallback taken over: cancelling is what silences it.
            val takenOver: Set<String> = list.rings.map { it.id }.filter { it in controller.fallbacks.value }.toSet()
            takenOver.forEach { controller.notifications.cancel(it) }
            controller.fallbacks.update { it - takenOver }
            list.rings.filter { it.id in takenOver }.forEach { ring ->
                controller.scope.launch { controller.guarded { controller.takenOver(ring) } }
            }

            val next: Shown = shown(oldest)
            if (next != front) {
                if (!foreground(oldest, takesScreen = oldest.id == newest.id)) return
                front = next
            }
            // Whatever is tagged and no longer among the later ones has ended or is now the service's own.
            (others.keys - shownLater.keys).forEach { controller.notifications.cancel(it) }
            for (ring: Ring in later) {
                if (ring.id in takenOver || others[ring.id] != shownLater[ring.id]) {
                    val notification: Notification =
                        controller.notifications.ringing(ring, takesScreen = ring.id == newest.id)
                    controller.notifications.post(ring.id, notification)
                }
            }
            others = shownLater

            audio.play(list.soundOwner)
            vibrator.vibrate(list.vibrationOwner)
            releaseEnded(list)
        }

        private fun releaseEnded(list: RingList) {
            val ids: Set<String> = list.rings.map { it.id }.toSet()
            val ended: Boolean = (rung - ids).isNotEmpty()
            rung = ids
            if (ended) resend(list)
        }

        /** Sends an intent per ringing alarm, so that the ones received so far can be released. */
        private fun resend(list: RingList) {
            staleUpTo = lastStartId
            for (ring: Ring in list.rings) {
                try {
                    startService(
                        RingIntents.service(
                            this@AlarmRingService,
                            ring.alarm,
                            controller.process,
                            controller.config,
                            controller.screenOf(ring),
                        ),
                    )
                } catch (exception: Exception) {
                    controller.log(exception)
                }
            }
        }

        private fun shown(ring: Ring): Shown = Shown(ring, controller.reposts.value[ring.id] ?: 0)

        /**
         * What the service shows before the core holds a ring, without asking the app anything: this
         * is the main thread, in front of a deadline. [screen] came with the intent; a ring being
         * restored opens it from here, since the system takes a full-screen intent from a new
         * notification, not from an update.
         */
        private fun provisional(alarm: ScheduledAlarm, screen: PendingIntent?): Ring = Ring(
            alarm,
            RingPresentation(
                title = alarm.notification.title,
                stopLabel = "",
                body = alarm.notification.body,
                platform = AndroidRingOptions(screen = screen?.let { RingScreen.Custom(it) } ?: RingScreen.None),
            ),
        )

        private fun holdAwake() {
            if (wakeLock != null || !controller.device.has(Manifest.permission.WAKE_LOCK)) return
            val power = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kmptoolkit:ringing").apply {
                setReferenceCounted(false)
                // No timeout: an alarm rings until stopped, and every way out releases it.
                acquire()
            }
        }

        /** Nothing rings. A start still on its way keeps the service and is answered then. */
        private fun quit() {
            others.keys.forEach { controller.notifications.cancel(it) }
            close()
            stopForeground(STOP_FOREGROUND_REMOVE)
            session = null
            stopSelf(lastStartId)
        }

        /** Releases the device; the rings, if any, stay in the core for a redelivery. */
        fun close() {
            controller.serviceRunning.value = false
            scope.cancel()
            audio.release()
            vibrator.release()
            wakeLock?.release()
            wakeLock = null
        }
    }

    private data class Shown(val ring: Ring, val repost: Int)
}
