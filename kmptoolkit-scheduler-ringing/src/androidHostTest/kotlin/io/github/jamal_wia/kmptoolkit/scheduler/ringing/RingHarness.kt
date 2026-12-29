package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduleResult
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import io.github.jamal_wia.kmptoolkit.scheduler.testing.RecordingAlarmScheduler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowNotificationManager
import org.robolectric.shadows.ShadowService

internal const val NOTIFICATION_ID: Int = 77
internal const val CHANNEL: String = "ring"
internal const val FALLBACK_CHANNEL: String = "ring-fallback"

internal val ringingConfig: AndroidAlarmRingingConfig = AndroidAlarmRingingConfig(
    channel = RingChannel(CHANNEL, "Alarms"),
    fallbackChannel = RingChannel(FALLBACK_CHANNEL, "Alarms without service"),
    notificationId = NOTIFICATION_ID,
    smallIcon = android.R.drawable.ic_lock_idle_alarm,
)

/** Everything an app has to declare. */
internal val allPermissions: List<String> = listOf(
    Manifest.permission.FOREGROUND_SERVICE,
    Manifest.permission.FOREGROUND_SERVICE_SYSTEM_EXEMPTED,
    Manifest.permission.VIBRATE,
    Manifest.permission.WAKE_LOCK,
    Manifest.permission.USE_FULL_SCREEN_INTENT,
)

/** Robolectric's own shadow answers `false` for the full-screen right and cannot be told otherwise. */
@Implements(NotificationManager::class)
class FullScreenShadowNotificationManager : ShadowNotificationManager() {

    @Implementation(minSdk = 34)
    fun canUseFullScreenIntent(): Boolean = allowed

    /** Run once, just before a notification of this tag is removed. */
    @Implementation
    override fun cancel(tag: String?, id: Int) {
        val hook: (() -> Unit)? = onCancel.remove(tag)
        hook?.invoke()
        super.cancel(tag, id)
    }

    companion object {
        var allowed: Boolean = true
        val onCancel: MutableMap<String?, () -> Unit> = mutableMapOf()
    }
}

/** Keeps what a service showed in the foreground, which stopping it makes Robolectric forget. */
@Implements(Service::class)
class RecordingShadowService : ShadowService() {

    @Implementation
    override fun startForeground(id: Int, notification: Notification) {
        foregrounded += notification
        super.startForeground(id, notification)
    }

    @Implementation(minSdk = 29)
    override fun startForeground(id: Int, notification: Notification, foregroundServiceType: Int) {
        foregrounded += notification
        super.startForeground(id, notification, foregroundServiceType)
    }

    companion object {
        val foregrounded: MutableList<Notification> = mutableListOf()
    }
}

internal class FakePlayback(val source: RingSource, var level: Float, val fail: () -> Unit) : RingPlayback {
    var released: Boolean = false

    override fun setVolume(volume: Float) {
        level = volume
    }

    override fun release() {
        released = true
    }
}

internal class FakePlayers : RingPlayers {
    val opened: MutableList<FakePlayback> = mutableListOf()
    val tried: MutableList<RingSource> = mutableListOf()
    var playable: (RingSource) -> Boolean = { true }

    /** A source this answers false for opens and never says it can be heard. */
    var ready: (RingSource) -> Boolean = { true }

    val playing: List<FakePlayback> get() = opened.filterNot { it.released }

    override fun open(source: RingSource, volume: Float, onReady: () -> Unit, onFailure: () -> Unit): RingPlayback? {
        tried += source
        if (!playable(source)) return null
        val playback = FakePlayback(source, volume, onFailure)
        opened += playback
        if (ready(source)) onReady()
        return playback
    }
}

/** An application context that can be told to refuse a foreground start, as the system does. */
internal class RefusingContext(base: Context) : ContextWrapper(base) {
    var refusal: RuntimeException? = null

    /** The system drops a start without saying why. */
    var drops: Boolean = false

    override fun startForegroundService(service: Intent): ComponentName? {
        refusal?.let { throw it }
        return if (drops) null else super.startForegroundService(service)
    }

    override fun startService(service: Intent): ComponentName? {
        refusal?.let { throw it }
        return if (drops) null else super.startService(service)
    }
}

/** One process: the controller an app creates, with the system's side driven by hand. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class RingHarness(
    private val test: TestScope,
    val scheduler: RecordingAlarmScheduler = RecordingAlarmScheduler(),
) {
    val app: Application = RuntimeEnvironment.getApplication()
    val context = RefusingContext(app)
    val players = FakePlayers()
    val events: MutableList<AlarmRingingEvent> = mutableListOf()
    var presented: (ScheduledAlarm) -> RingPresentation = { presentation() }
    var listening: suspend (AlarmRingingEvent) -> Unit = {}
    val notifications: NotificationManager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private val dispatcher = StandardTestDispatcher(test.testScheduler)

    /** While set, a snooze stays in flight, holding the core's lock. */
    var gate: CompletableDeferred<Unit>? = null

    private val gated: AlarmScheduler = object : AlarmScheduler by scheduler {
        override suspend fun schedule(alarm: ScheduledAlarm): AlarmScheduleResult {
            gate?.await()
            return scheduler.schedule(alarm)
        }
    }

    val controller: RingController = RingController(
        context = context,
        scheduler = { gated },
        config = ringingConfig,
        presentations = { presented(it) },
        listener = { event ->
            events += event
            listening(event)
        },
        background = dispatcher,
        main = dispatcher,
        now = { test.currentTime },
        players = players,
    ).also { RingingDispatch.install(it) }

    private var service: ServiceController<AlarmRingService>? = null
    private var startId: Int = 0

    fun run() {
        test.runCurrent()
    }

    suspend fun fire(alarm: ScheduledAlarm = alarm("a")) {
        controller.handler(alarm.type).onFire(alarm)
    }

    /** The start intents sent since the last call, to any service. */
    fun sent(): List<Intent> = generateSequence { shadowOf(app).nextStartedService }.toList()

    /** Hands [intent] to the ring service, creating it first if it is not there. */
    fun deliver(intent: Intent): AlarmRingService {
        val current: ServiceController<AlarmRingService> = service
            ?: Robolectric.buildService(AlarmRingService::class.java).create().also { service = it }
        current.get().onStartCommand(intent, 0, ++startId)
        run()
        return current.get()
    }

    /** Fires [alarm] and lets the service it starts run. */
    suspend fun ring(alarm: ScheduledAlarm = alarm("a")): AlarmRingService {
        fire(alarm)
        return deliver(sent().single())
    }

    fun service(): AlarmRingService = requireNotNull(service).get()

    fun destroyService() {
        requireNotNull(service).destroy()
        service = null
    }

    /** The service's own notification: the newest alarm's. */
    fun front(): Notification = shadowOf(service()).lastForegroundNotification

    fun posted(tag: String): Notification? = shadowOf(notifications).getNotification(tag, NOTIFICATION_ID)

    /** Presses a button of [notification], as the system would. */
    fun press(notification: Notification, label: String) {
        send(notification.actions.single { it.title.toString() == label }.actionIntent)
    }

    fun send(intent: PendingIntent) {
        RingActionReceiver().onReceive(app, shadowOf(intent).savedIntent)
        run()
    }
}

internal fun Notification.title(): String? = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()

internal fun Notification.buttons(): List<String> = actions?.map { it.title.toString() }.orEmpty()

internal fun allow(permissions: List<String> = allPermissions) {
    shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(*permissions.toTypedArray())
    ShadowAlarmManager.setCanScheduleExactAlarms(true)
    FullScreenShadowNotificationManager.allowed = true
    FullScreenShadowNotificationManager.onCancel.clear()
}

internal fun forbid(permission: String) {
    shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(permission)
}

internal fun notificationsOff(app: Application) {
    shadowOf(app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).setNotificationsEnabled(false)
}

internal fun sdkAlarmManager(app: Application): AlarmManager =
    app.getSystemService(Context.ALARM_SERVICE) as AlarmManager

internal val appSound: Uri = Uri.parse("content://app/sound")
