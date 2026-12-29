package io.github.jamal_wia.kmptoolkit.sample.lab

import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import io.github.jamal_wia.kmptoolkit.permission.CommonPermission
import io.github.jamal_wia.kmptoolkit.permission.IosAlarmAuthorization
import io.github.jamal_wia.kmptoolkit.permission.IosAlarmAuthorizationStatus
import io.github.jamal_wia.kmptoolkit.permission.IosPermission
import io.github.jamal_wia.kmptoolkit.permission.IosPermissionOptions
import io.github.jamal_wia.kmptoolkit.permission.PermissionController
import io.github.jamal_wia.kmptoolkit.permission.createPermissionController
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmClockUnavailable
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import io.github.jamal_wia.kmptoolkit.scheduler.createAlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AlarmKitAlarm
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AlarmKitAlarmState
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AlarmKitAuthorization
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AlarmKitCountdown
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AlarmKitCustomButton
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AlarmKitLocalizedText
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AlarmKitOptions
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AlarmKitPause
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AlarmKitSchedule
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AlarmKitWeekday
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.IosAlarmRinging
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.createAlarmRinging
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarUnitHour
import platform.Foundation.NSCalendarUnitMinute
import platform.Foundation.NSCalendarUnitWeekday
import platform.Foundation.NSDate
import platform.Foundation.NSDateComponents
import platform.Foundation.NSUserDefaults
import platform.Foundation.dateWithTimeIntervalSince1970

private const val LOG_KEY: String = "alarmLab.events"
private const val LIMIT_KEY: String = "alarmLab.limitCount"
private const val LIMIT_CAP: Int = 1000

private val IOS_ALARM_FLAGS: List<String> =
    listOf("stop-intent", "custom-button", "bad-intent", "custom-sound", "catalog-title")

/** The App Intents live in the host app (the system does not find intents compiled into a library). */
private var intentFactories: Pair<(String) -> AlarmKitOptions, (String) -> Any>? = null

/** Called by the host app before anything schedules. */
public fun registerAlarmLabIntents(stopOptions: (String) -> AlarmKitOptions, customIntent: (String) -> Any) {
    intentFactories = stopOptions to customIntent
}

/** Called by the host app's intents, which the system may run with the app closed. */
public fun recordAlarmLabEvent(text: String) {
    log.add(text)
}

private val log: AlarmLabLog by lazy {
    val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults
    AlarmLabLog(defaults.stringForKey(LOG_KEY).orEmpty()) { defaults.setObject(it, forKey = LOG_KEY) }
}

private lateinit var scheduler: AlarmScheduler

private val ringing: IosAlarmRinging by lazy {
    createAlarmRinging(scheduler = { scheduler }) { alarm: ScheduledAlarm ->
        val flags: Set<String> = labFlags(alarm)
        labPresentation(alarm.id, flags, iosOptions(alarm.id, flags))
    }
}

internal val iosAlarmLab: AlarmLab by lazy {
    scheduler = createAlarmScheduler(alarmClockEngine = ringing.engine)
    AlarmLab(scheduler, ringing, log)
}

/** The permission screen's controller too: `IosPermission.Alarms` reaches AlarmKit through the ringing. */
internal val iosPermissions: PermissionController by lazy {
    createPermissionController(IosPermissionOptions(alarmAuthorization = RingingAlarmAuthorization(ringing)))
}

private class RingingAlarmAuthorization(private val ringing: IosAlarmRinging) : IosAlarmAuthorization {
    override suspend fun status(): IosAlarmAuthorizationStatus = ringing.authorization.first().toPermission()

    override suspend fun request(): IosAlarmAuthorizationStatus = ringing.requestAuthorization().toPermission()

    private fun AlarmKitAuthorization.toPermission(): IosAlarmAuthorizationStatus = when (this) {
        AlarmKitAuthorization.Authorized -> IosAlarmAuthorizationStatus.Authorized
        AlarmKitAuthorization.NotDetermined -> IosAlarmAuthorizationStatus.NotDetermined
        AlarmKitAuthorization.Denied, AlarmKitAuthorization.Unsupported -> IosAlarmAuthorizationStatus.Denied
    }
}

private fun iosOptions(id: String, flags: Set<String>, countdown: AlarmKitCountdown? = null): AlarmKitOptions {
    val factories = intentFactories
    val base: AlarmKitOptions = factories?.first?.takeIf { "stop-intent" in flags }?.invoke(id) ?: AlarmKitOptions()
    val intent: Any? = when {
        // Not an intent: the library must refuse it before arming anything.
        "bad-intent" in flags -> "not an intent"
        "custom-button" in flags -> factories?.second?.invoke(id)
        else -> null
    }
    return base.copy(
        localizedTitle = if ("catalog-title" in flags) AlarmKitLocalizedText("alarm_lab_title") else null,
        countdown = countdown,
        customButton = intent?.let { AlarmKitCustomButton("Open (app)", "bell", it) },
    )
}

/** The alarm screen with what only AlarmKit has. */
@Composable
internal fun IosAlarmLabScreen() {
    AlarmLabScreen(
        lab = iosAlarmLab,
        permissions = iosPermissions,
        permissionScenarios = listOf(
            PermissionScenario("AlarmKit", IosPermission.Alarms),
            PermissionScenario("Notifications (fallback)", CommonPermission.Notifications),
        ),
        platformFlags = IOS_ALARM_FLAGS,
    ) { id: String, flags: Set<String> -> AlarmKitPanel(id, flags) }
}

@Composable
private fun AlarmKitPanel(id: String, flags: Set<String>) {
    val scope: CoroutineScope = iosAlarmLab.scope
    val authorization: AlarmKitAuthorization? by remember { ringing.authorization }.collectAsState(null)
    val alarms: List<AlarmKitAlarmState>? by remember { ringing.alarms }.collectAsState(null)

    fun arm(what: String, schedule: AlarmKitSchedule?, countdown: AlarmKitCountdown? = null) {
        scope.launch {
            val answer: String = try {
                val presentation = labPresentation(id, flags, iosOptions(id, flags, countdown))
                "${ringing.schedule(AlarmKitAlarm(id, schedule, presentation)) ?: "armed"}"
            } catch (refused: IllegalArgumentException) {
                "${refused.message}"
            }
            log.add("$what $id: $answer")
        }
    }

    HorizontalDivider()
    Text("AlarmKit", style = MaterialTheme.typography.titleMedium)
    Text("authorization: $authorization")
    Text("alarms: ${alarms?.joinToString { "${it.uuid.take(8)} ${it.state}" }}")
    Buttons {
        Action("Request authorization") {
            scope.launch { log.add("authorization: ${ringing.requestAuthorization()}") }
        }
        Action("Time of day +2 min") { arm("time of day", inTwoMinutes(weekly = false)) }
        Action("Weekly +2 min") { arm("weekly", inTwoMinutes(weekly = true)) }
        Action("Timer 1 min") { arm("timer", null, countdown(1.minutes)) }
        Action("In 3 min, pre-alert 2 min") {
            arm("pre-alert", AlarmKitSchedule.Fixed(labNowMillis() + 3.minutes.inWholeMilliseconds), countdown(2.minutes))
        }
        Action("1 hour in the past") { arm("past", AlarmKitSchedule.Fixed(labNowMillis() - 3_600_000)) }
        Action("Pause") { scope.launch { ringing.pause(id); log.add("pause $id") } }
        Action("Resume") { scope.launch { ringing.resume(id); log.add("resume $id") } }
        Action("Find the alarm limit") { scope.launch { onLimitAlarms { findLimit() } } }
        Action("Cancel the limit alarms") { scope.launch { onLimitAlarms { cancelLimitAlarms() } } }
    }
}

private fun countdown(preAlert: Duration): AlarmKitCountdown = AlarmKitCountdown(
    title = "Counting (app)",
    preAlert = preAlert,
    pause = AlarmKitPause(pauseLabel = "Pause", pausedTitle = "Paused (app)", resumeLabel = "Resume"),
)

private fun inTwoMinutes(weekly: Boolean): AlarmKitSchedule.Daytime {
    val date: NSDate = NSDate.dateWithTimeIntervalSince1970((labNowMillis() + 120_000) / 1000.0)
    val parts: NSDateComponents = NSCalendar.currentCalendar.components(
        NSCalendarUnitHour or NSCalendarUnitMinute or NSCalendarUnitWeekday,
        fromDate = date,
    )
    // NSCalendar counts from Sunday = 1, AlarmKitWeekday from Monday.
    val today: AlarmKitWeekday = AlarmKitWeekday.entries[((parts.weekday + 5) % 7).toInt()]
    return AlarmKitSchedule.Daytime(
        hour = parts.hour.toInt(),
        minute = parts.minute.toInt(),
        weekdays = if (weekly) setOf(today) else emptySet(),
    )
}

/** One walk over the limit alarms at a time: two would overwrite each other's count and leave alarms armed. */
private val limitWalk: Mutex = Mutex()

private suspend fun onLimitAlarms(walk: suspend () -> Unit) {
    if (!limitWalk.tryLock()) {
        log.add("limit: still working, wait for its line")
        return
    }
    try {
        walk()
    } finally {
        limitWalk.unlock()
    }
}

/** Arms stop-only alarms a day ahead until AlarmKit refuses one. */
private suspend fun findLimit() {
    // Alarms of an earlier search would fill the limit and be forgotten by the new count.
    cancelLimitAlarms()
    val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults
    var accepted = 0
    var answer: AlarmClockUnavailable? = null
    while (answer == null && accepted < LIMIT_CAP) {
        defaults.setInteger((accepted + 1).toLong(), forKey = LIMIT_KEY)
        val alarm = AlarmKitAlarm(
            id = "limit-$accepted",
            schedule = AlarmKitSchedule.Fixed(labNowMillis() + 86_400_000),
            presentation = labPresentation("limit-$accepted", emptySet(), platform = null),
        )
        answer = ringing.schedule(alarm)
        if (answer == null) accepted++
    }
    log.add("limit: $accepted accepted, then $answer")
}

private suspend fun cancelLimitAlarms() {
    val count: Int = NSUserDefaults.standardUserDefaults.integerForKey(LIMIT_KEY).toInt()
    repeat(count) { ringing.cancel("limit-$it") }
    log.add("cancelled $count limit alarms")
}
