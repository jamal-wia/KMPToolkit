package io.github.jamal_wia.kmptoolkit.sample.lab

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.jamal_wia.kmptoolkit.permission.ExplanationPolicy
import io.github.jamal_wia.kmptoolkit.permission.PermissionController
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmClockFallback
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmDelivery
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmNotification
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.AlarmRinging
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingPlatformOptions
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingPresentation
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.RingSnooze
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The alarm type the sample's ringing handles. */
public const val LAB_ALARM_TYPE: String = "lab-alarm"

/** The options of one alarm travel in its payload: a new process builds the presentation from the alarm alone. */
private const val FLAGS_KEY: String = "lab-flags"
private const val LOG_LIMIT: Int = 300

/** The two alarms of the screen, so that two can ring at once. */
private val ALARM_IDS: List<String> = listOf("lab-a", "lab-b")

private val DELAYS: List<Pair<String, Int>> =
    listOf("1 s" to 1, "15 s" to 15, "1 min" to 60, "3 min" to 180, "10 min" to 600, "1 h" to 3_600, "8 h" to 28_800)

private val FLAGS: List<String> =
    listOf("snooze", "long-texts", "blank-stop-label", "tint-light", "tint-dark", "standard-delivery", "fail-no-fallback")

/** Options of which only one can apply: choosing one drops the others of its group. */
private val EXCLUSIVE_FLAGS: List<Set<String>> = listOf(
    setOf("tint-light", "tint-dark"),
    setOf("limit-stop-30s", "limit-snooze-30s"),
    setOf("silent", "broken-sound"),
    setOf("custom-button", "bad-intent"),
)

private fun toggled(flags: Set<String>, flag: String, on: Boolean): Set<String> {
    if (!on) return flags - flag
    val others: Set<String> = EXCLUSIVE_FLAGS.firstOrNull { flag in it }.orEmpty()
    return flags - others + flag
}

public fun labNowMillis(): Long = Clock.System.now().toEpochMilliseconds()

public fun labFlags(alarm: ScheduledAlarm): Set<String> =
    alarm.payload[FLAGS_KEY].orEmpty().split(',').filter { it.isNotEmpty() }.toSet()

/** What the sample's `RingPresentationResolver` answers; the sample's texts are not localized. */
public fun labPresentation(
    id: String,
    flags: Set<String>,
    platform: RingPlatformOptions?,
): RingPresentation = RingPresentation(
    title = if ("long-texts" in flags) "Alarm $id with a very long title ".repeat(4) else "Alarm $id",
    stopLabel = if ("blank-stop-label" in flags) "" else "Stop (app)",
    body = if ("long-texts" in flags) "A very long body of the alarm. ".repeat(20) else "Body of $id",
    snooze = if ("snooze" in flags) RingSnooze(label = "Snooze (app)", duration = 1.minutes) else null,
    tintArgb = when {
        "tint-light" in flags -> 0xFFFFE082.toInt()
        "tint-dark" in flags -> 0xFF1A237E.toInt()
        else -> null
    },
    soundFileName = if ("custom-sound" in flags) "alarm_lab.wav" else null,
    platform = platform,
)

/** The event log of the alarm screen, kept across processes: most of the checks end with the app killed. */
public class AlarmLabLog(stored: String, private val save: (String) -> Unit) {
    private val state: MutableStateFlow<List<String>> = MutableStateFlow(stored.lines().filter { it.isNotEmpty() })
    public val lines: StateFlow<List<String>> = state.asStateFlow()

    public fun add(text: String) {
        val seconds: Long = labNowMillis() / 1000 % 86_400
        val time: String = listOf(seconds / 3600, seconds / 60 % 60, seconds % 60)
            .joinToString(":") { it.toString().padStart(2, '0') }
        state.update { (listOf("$time UTC  $text") + it).take(LOG_LIMIT) }
        persist()
    }

    public fun clear() {
        state.value = emptyList()
        persist()
    }

    /** Lines arrive from several threads: whoever saves last checks that what it saved is still the newest list. */
    private fun persist() {
        do {
            val saved: List<String> = state.value
            save(saved.joinToString("\n"))
        } while (saved !== state.value)
    }
}

/** The scheduler and the ringing of the sample; each platform builds them once per process. */
public class AlarmLab(
    public val scheduler: AlarmScheduler,
    public val ringing: AlarmRinging,
    public val log: AlarmLabLog,
) {
    /** The buttons work in this scope, not the composition's: a rotation must not cancel a `schedule` half-way. */
    public val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
}

/**
 * The alarm ringing screen.
 *
 * @param platformFlags the options only this platform has; they reach the platform's presentation resolver.
 * @param platformPanel what only this platform can do, for the chosen id and options.
 */
@Composable
public fun AlarmLabScreen(
    lab: AlarmLab,
    permissions: PermissionController,
    permissionScenarios: List<PermissionScenario>,
    platformFlags: List<String>,
    modifier: Modifier = Modifier,
    platformPanel: @Composable (id: String, flags: Set<String>) -> Unit = { _, _ -> },
) {
    var id: String by rememberSaveable { mutableStateOf(ALARM_IDS.first()) }
    var delaySeconds: Int by rememberSaveable { mutableStateOf(15) }
    var chosen: String by rememberSaveable { mutableStateOf("snooze") }
    val flags: Set<String> = chosen.split(',').filter { it.isNotEmpty() }.toSet()
    val scope: CoroutineScope = lab.scope

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Alarm ringing", style = MaterialTheme.typography.headlineSmall)
        permissionScenarios.forEach { scenario: PermissionScenario ->
            key(scenario.title) { ScenarioPanel(scenario, permissions, ExplanationPolicy()) }
        }
        HorizontalDivider()
        Text("Alarm", style = MaterialTheme.typography.titleMedium)
        Buttons { ALARM_IDS.forEach { candidate -> Switch(candidate, id == candidate) { id = candidate } } }
        Buttons { DELAYS.forEach { (label, value) -> Switch(label, delaySeconds == value) { delaySeconds = value } } }
        Buttons {
            (FLAGS + platformFlags).forEach { flag: String ->
                Switch(flag, flag in flags) { on -> chosen = toggled(flags, flag, on).joinToString(",") }
            }
        }
        Buttons {
            Action("Schedule") {
                scope.launch {
                    val answer: String = try {
                        "${lab.scheduler.schedule(labAlarm(id, delaySeconds, flags))}"
                    } catch (refused: IllegalArgumentException) {
                        // A wrong platform option, such as an iOS intent of another type, is a programming error.
                        "${refused.message}"
                    }
                    lab.log.add("schedule $id in $delaySeconds s: $answer")
                }
            }
            Action("Stop") { scope.launch { lab.ringing.stop(id); lab.log.add("stop $id") } }
            Action("Snooze") { scope.launch { lab.log.add("snooze $id: ${lab.ringing.snooze(id)}") } }
            Action("Cancel") { scope.launch { lab.ringing.cancel(id); lab.log.add("cancel $id") } }
            Action("Scheduler cancel") {
                scope.launch { lab.scheduler.cancel(id); lab.log.add("scheduler cancel $id") }
            }
            Action("Readiness") { scope.launch { lab.log.add("readiness: ${lab.ringing.readiness()}") } }
        }
        ALARM_IDS.forEach { candidate: String ->
            key(candidate) {
                val ringing: Boolean by remember { lab.ringing.isRinging(candidate) }.collectAsState(false)
                Text("$candidate rings: $ringing", style = MaterialTheme.typography.bodyMedium)
            }
        }
        platformPanel(id, flags)
        HorizontalDivider()
        Text("Events", style = MaterialTheme.typography.titleMedium)
        Action("Clear events", lab.log::clear)
        val lines: List<String> by lab.log.lines.collectAsState()
        lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

private fun labAlarm(id: String, delaySeconds: Int, flags: Set<String>): ScheduledAlarm = ScheduledAlarm(
    id = id,
    type = LAB_ALARM_TYPE,
    fireAtEpochMillis = labNowMillis() + delaySeconds * 1000L,
    notification = AlarmNotification(title = "Alarm $id", body = "Body of $id", channelId = "lab-alarm"),
    payload = mapOf(FLAGS_KEY to flags.joinToString(",")),
    delivery = if ("standard-delivery" in flags) {
        AlarmDelivery.Standard
    } else {
        AlarmDelivery.AlarmClock(
            if ("fail-no-fallback" in flags) AlarmClockFallback.Fail else AlarmClockFallback.Standard,
        )
    },
)
