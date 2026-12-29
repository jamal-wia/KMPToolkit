package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.content.Context
import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmHandler
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlinx.coroutines.flow.StateFlow

/**
 * [AlarmRinging] on Android: a foreground service with sound, vibration and a notification.
 *
 * Only this library implements it, so implementing it requires opting in to [ToolkitInheritanceApi].
 */
@SubclassOptInRequired(ToolkitInheritanceApi::class)
public interface AndroidAlarmRinging : AlarmRinging {

    /** The handler that makes a fired alarm of [type] ring. Pass it to `createAlarmScheduler`. */
    public fun handler(type: String): AlarmHandler

    /** The alarms ringing now, oldest first; what an app's own ringing screen draws. */
    public val ringing: StateFlow<List<RingingAlarm>>

    /**
     * [alarm] as the app knows it. A snooze is armed under an id of its own with a reserved payload key;
     * this gives the alarm's id back and removes the key. Any other alarm is returned unchanged. Use it
     * wherever the scheduler hands you an armed alarm, an `AlarmShowIntentResolver` above all.
     */
    public fun originalOf(alarm: ScheduledAlarm): ScheduledAlarm
}

/**
 * Creates the Android ringing.
 *
 * **Call this from `Application.onCreate`**, like `createAlarmScheduler`: an alarm, a notification
 * button or a restarted service may be the first thing a new process runs. The latest instance is the
 * one the system's components use.
 *
 * ```kotlin
 * ringing = createAlarmRinging(this, { scheduler }, config, presentation, listener)
 * scheduler = createAlarmScheduler(this, handlers = listOf(ringing.handler("wake-up")))
 * ```
 *
 * @param context any context; the application context is taken from it.
 * @param scheduler arms snoozes and cancels; asked at use time, so it may be created after this. Its
 *   calls must return promptly: a snooze in flight holds back `stop` for every alarm.
 * @param config the app's channel ids, notification id and icon.
 * @param presentation the texts and look of each alarm. Should it throw, the alarm still rings with the
 *   alarm's own notification title and body and no buttons; tapping or dismissing it stops it.
 * @param listener told what happens to ringing alarms.
 */
public fun createAlarmRinging(
    context: Context,
    scheduler: () -> AlarmScheduler,
    config: AndroidAlarmRingingConfig,
    presentation: RingPresentationResolver,
    listener: AlarmRingingListener = AlarmRingingListener {},
): AndroidAlarmRinging {
    val controller = RingController(context.applicationContext, scheduler, config, presentation, listener)
    RingingDispatch.install(controller)
    return controller
}
