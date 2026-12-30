package io.github.jamal_wia.kmptoolkit.sample.lab

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.jamal_wia.kmptoolkit.permission.AfterRefusalExplanation
import io.github.jamal_wia.kmptoolkit.permission.AvailabilityHandling
import io.github.jamal_wia.kmptoolkit.permission.CommonPermission
import io.github.jamal_wia.kmptoolkit.permission.ExplanationNext
import io.github.jamal_wia.kmptoolkit.permission.ExplanationPolicy
import io.github.jamal_wia.kmptoolkit.permission.Permission
import io.github.jamal_wia.kmptoolkit.permission.PermissionController
import io.github.jamal_wia.kmptoolkit.permission.PermissionFlowState
import io.github.jamal_wia.kmptoolkit.permission.PermissionRequestFlow
import io.github.jamal_wia.kmptoolkit.permission.compose.PermissionExplanationHost
import io.github.jamal_wia.kmptoolkit.permission.compose.PermissionExplanationRequest
import io.github.jamal_wia.kmptoolkit.permission.compose.rememberPermissionRequestFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** One flow of the permission screen. */
public class PermissionScenario(
    public val title: String,
    public val permission: Permission,
    public val requiresFullAccess: Boolean = false,
)

/** The channel of the "Notification channel" scenario; the Android application creates it. */
public const val LAB_CHANNEL_ID: String = "lab-orders"

private val SCENARIOS: List<PermissionScenario> = listOf(
    PermissionScenario("Camera", CommonPermission.Camera),
    PermissionScenario("Location (full access needed)", CommonPermission.Location, requiresFullAccess = true),
    PermissionScenario("Background location", CommonPermission.LocationBackground),
    PermissionScenario("Photos", CommonPermission.PhotoLibrary),
    PermissionScenario("Bluetooth", CommonPermission.BluetoothConnect),
    PermissionScenario("Motion activity", CommonPermission.MotionActivity),
    PermissionScenario("Notification channel", CommonPermission.NotificationChannel(LAB_CHANNEL_ID)),
    PermissionScenario("NFC", CommonPermission.Nfc),
)

/** Every moment stops, so that each explanation can be seen. */
private val EVERY_MOMENT: ExplanationPolicy = ExplanationPolicy(
    beforeFirstRequest = true,
    afterRefusal = AfterRefusalExplanation.Always,
    settingsOnly = true,
    stillMissingAfterSettings = true,
    beforeSettingsScreen = true,
    partialGrant = true,
    restricted = true,
    serviceDisabled = AvailabilityHandling.Explain,
    hardwareAbsent = AvailabilityHandling.Explain,
    notificationChannelDisabled = AvailabilityHandling.Explain,
)

/** The permission screen: each explanation moment of the flow, and the checklist to walk them. */
@Composable
public fun PermissionLabScreen(
    permissions: PermissionController,
    platform: LabPlatform,
    checklist: PermissionChecklistStore,
    modifier: Modifier = Modifier,
    platformScenarios: List<PermissionScenario> = emptyList(),
) {
    var libraryDefaults: Boolean by rememberSaveable { mutableStateOf(false) }
    val policy: ExplanationPolicy = if (libraryDefaults) ExplanationPolicy() else EVERY_MOMENT
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Permission explanations", style = MaterialTheme.typography.headlineSmall)
        Text(platform.description, style = MaterialTheme.typography.bodySmall)
        Switch("Library default policy (off: stop at every moment)", libraryDefaults) { libraryDefaults = it }
        (SCENARIOS + platformScenarios).forEach { scenario: PermissionScenario ->
            key(scenario.title) { ScenarioPanel(scenario, permissions, policy) }
        }
        HorizontalDivider()
        ChecklistPanel(platform, checklist)
    }
}

@Composable
internal fun ScenarioPanel(scenario: PermissionScenario, permissions: PermissionController, policy: ExplanationPolicy) {
    val flow: PermissionRequestFlow =
        rememberPermissionRequestFlow(scenario.permission, permissions, policy, scenario.requiresFullAccess)
    val state: PermissionFlowState by flow.state.collectAsState()
    val scope: CoroutineScope = rememberCoroutineScope()
    HorizontalDivider()
    Text(scenario.title, style = MaterialTheme.typography.titleMedium)
    Text("$state", style = MaterialTheme.typography.bodySmall)
    Buttons {
        Action("Start") { scope.launch { flow.start() } }
        Action("Refresh") { scope.launch { flow.refresh() } }
        Action("Reset") { flow.reset() }
        Action("App settings") { permissions.openSettings(scenario.permission) }
    }
    PermissionExplanationHost(flow) { request: PermissionExplanationRequest ->
        AlertDialog(
            onDismissRequest = request::decline,
            title = { Text("${scenario.title}: ${request.moment}") },
            text = { Text("The app's own explanation goes here. Continue does: ${request.next}") },
            confirmButton = { TextButton(onClick = request::accept) { Text(label(request.next)) } },
            dismissButton = { TextButton(onClick = request::decline) { Text("Not now") } },
        )
    }
}

private fun label(next: ExplanationNext): String = when (next) {
    ExplanationNext.SystemDialog -> "Continue"
    ExplanationNext.SystemScreen -> "Open system screen"
    ExplanationNext.AppSettings -> "Open app settings"
    ExplanationNext.ServiceSettings -> "Turn on"
    ExplanationNext.None -> "OK"
}

@Composable
private fun ChecklistPanel(platform: LabPlatform, checklist: PermissionChecklistStore) {
    val results: PermissionResults? by checklist.results.collectAsState()
    val error: String? by checklist.error.collectAsState()
    var exported: String by rememberSaveable { mutableStateOf("") }
    Text("Checklist", style = MaterialTheme.typography.titleMedium)
    error?.let { Text(it) }
    val current: PermissionResults = results ?: return
    OutlinedTextField(
        value = current.device,
        onValueChange = checklist::setDevice,
        label = { Text("Device and OS build") },
        singleLine = true,
    )
    Action("Export results") {
        exported = platform.exportText(PermissionChecklist.report(platform.description, current))
    }
    if (exported.isNotEmpty()) Text(exported, style = MaterialTheme.typography.bodySmall)
    PermissionChecklist.rows.forEach { row: ChecklistRow ->
        val entry: ChecklistEntry = current.entries[row.id] ?: ChecklistEntry()
        Text("${row.id}  ${row.text}", style = MaterialTheme.typography.bodyMedium)
        Buttons {
            listOf(Verdict.PASS, Verdict.FAIL, Verdict.NOT_APPLICABLE).forEach { verdict: Verdict ->
                Switch(verdict.label, entry.verdict == verdict) { on ->
                    checklist.setEntry(row.id) { it.copy(verdict = if (on) verdict else Verdict.OPEN) }
                }
            }
        }
        if (entry.verdict != Verdict.OPEN || entry.note.isNotEmpty()) {
            OutlinedTextField(
                value = entry.note,
                onValueChange = { text: String -> checklist.setEntry(row.id) { it.copy(note = text) } },
                label = { Text("${row.id} observation") },
                singleLine = true,
            )
        }
    }
}
