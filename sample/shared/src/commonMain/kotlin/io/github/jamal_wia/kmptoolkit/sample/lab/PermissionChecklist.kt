package io.github.jamal_wia.kmptoolkit.sample.lab

import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.Paths
import io.github.jamal_wia.kmptoolkit.files.withIo
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The device rows of the permission explanations: one per moment, walked on the permission screen. */
public object PermissionChecklist {
    public val rows: List<ChecklistRow> = listOf(
        ChecklistRow("P1", "Fresh install, Camera, Start: BeforeFirstRequest, then Continue shows the system dialog; Not now ends the flow"),
        ChecklistRow("P2", "Android: deny the Camera dialog once, Start: AfterRefusal. iOS: N/A for Camera, see P2a"),
        ChecklistRow("P2a", "iOS: allow Background location While Using, Start: AfterRefusal, Continue offers Always"),
        ChecklistRow("P3", "Camera refused for good (Android: deny twice; iOS: deny once): SettingsOnly at once after the refusal, without a tap; Continue opens app settings"),
        ChecklistRow("P4", "From P3 change nothing in settings and come back: StillMissingAfterSettings, without a tap"),
        ChecklistRow("P4a", "From P3 allow it in settings and come back: Granted (iOS restarts the app: open the permission screen again: Granted)"),
        ChecklistRow("P5", "Android: Draw over apps, Start: BeforeSettingsScreen, Continue opens the system screen; come back: resolves. iOS: N/A"),
        ChecklistRow("P5a", "Android 11+: allow Location, then Background location, Start: BeforeSettingsScreen, not a dialog. iOS: N/A"),
        ChecklistRow("P6", "Allow approximate location (Android 12+, iOS precise off) or selected photos (iOS, Android 14): no explanation right after the dialog; Start: PartialGrant"),
        ChecklistRow("P7", "Camera restricted (iOS Screen Time; Android: a device owner such as Test DPC denies the permission), Start: Restricted, OK only"),
        ChecklistRow("P8", "Location allowed, then switched off on the device, Start: ServiceDisabled, Turn on opens settings; switch on, come back"),
        ChecklistRow("P8c", "iOS: fresh install, Location Services off, Location, Start: ServiceDisabled, no system dialog. Android: N/A"),
        ChecklistRow("P8a", "Bluetooth allowed, then off, Start: ServiceDisabled (Android turns it on in place; iOS: message only)"),
        ChecklistRow("P8b", "No such hardware (Motion activity or Camera on a device without it): HardwareAbsent; N/A if the device has all"),
        ChecklistRow("P9", "Library default policy, location allowed then switched off, Start. Android: Granted; iOS: ServiceDisabled"),
        ChecklistRow("P10", "Rotate, or switch dark theme, with an explanation up: the same explanation stays"),
        ChecklistRow("P11", "Android: rotate with the system dialog up, allow: the state becomes Granted"),
        ChecklistRow("P12", "Android, Don't keep activities on: go to settings from SettingsOnly and come back: StillMissing or Granted"),
        ChecklistRow("P13", "Double tap Continue: one system dialog or one trip to settings"),
        ChecklistRow("P14", "Android 8+: Notification channel granted, switch the lab-orders channel off in settings, Start: NotificationChannelDisabled, Continue opens the channel page; switch on, come back: Granted. iOS: Granted (no channel switch)"),
        ChecklistRow("P14a", "Android 9+: switch the Lab group off, Start: NotificationChannelDisabled (group), Continue opens the app's notification page. iOS: N/A"),
        ChecklistRow("P14b", "Library default policy, channel off, Start: Granted. iOS: N/A"),
        ChecklistRow("P14c", "Android: switch the lab-orders channel and the app notifications off, Start: SettingsOnly (or a dialog), Continue opens the app notification page, not the channel page; switch notifications on, come back: NotificationChannelDisabled. iOS: N/A"),
        ChecklistRow("P15", "Android: NFC off, Start: ServiceDisabled(Nfc), Continue shows the NFC panel (Android 10+) or NFC settings; switch on, come back: Granted. iOS: N/A (no switch)"),
        ChecklistRow("P15a", "No NFC reader (iPad, Simulator, a phone without NFC): HardwareAbsent; N/A if the device has one"),
    )

    /** The report the owner sends back: every row, filled or not, under the device and platform. */
    public fun report(platform: String, results: PermissionResults): String = buildString {
        appendLine("Permission explanation device checks")
        appendLine("platform: $platform")
        appendLine("device and OS build: ${results.device}")
        for (row in rows) {
            val entry: ChecklistEntry = results.entries[row.id] ?: ChecklistEntry()
            appendLine("${row.id} | ${entry.verdict.label} | ${entry.note} | ${row.text}")
        }
    }
}

public data class PermissionResults(
    public val device: String = "",
    public val entries: Map<String, ChecklistEntry> = emptyMap(),
)

/**
 * Keeps the [PermissionChecklist] results in a file, so that they survive the trips to settings, on which the system may
 * end the app. One instance per process: it is the only writer of the file.
 */
public class PermissionChecklistStore(
    private val files: FileAccess,
    directory: String,
    scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val path: String = Paths.join(directory, "permission-checklist.tsv")

    private val _results: MutableStateFlow<PermissionResults?> = MutableStateFlow(null)

    /** Null until the file is read; it stays null if the file cannot be read, so that it is not overwritten. */
    public val results: StateFlow<PermissionResults?> = _results.asStateFlow()

    private val _error: MutableStateFlow<String?> = MutableStateFlow(null)
    public val error: StateFlow<String?> = _error.asStateFlow()

    init {
        scope.launch {
            val stored: PermissionResults = read() ?: return@launch
            _results.value = stored
            _results.filterNotNull().collect { now: PermissionResults -> if (now !== stored) write(now) }
        }
    }

    public fun setDevice(text: String) {
        _results.update { it?.copy(device = text) }
    }

    public fun setEntry(id: String, transform: (ChecklistEntry) -> ChecklistEntry) {
        _results.update { now: PermissionResults? ->
            now?.copy(entries = now.entries + (id to transform(now.entries[id] ?: ChecklistEntry())))
        }
    }

    private suspend fun read(): PermissionResults? {
        val read: FileResult<ByteArray> = files.withIo(io) { _ -> readBytes(path, MAX_BYTES) }
        return when (read) {
            is FileResult.Success -> {
                val (device, entries) = Checklist.decode(read.value.decodeToString())
                PermissionResults(device, entries)
            }
            is FileResult.Failure -> if (read.error is FileError.NotFound) {
                PermissionResults()
            } else {
                _error.value = "checklist not read: ${read.error}"
                null
            }
        }
    }

    private suspend fun write(results: PermissionResults) {
        val bytes: ByteArray = Checklist.encode(results.device, results.entries).encodeToByteArray()
        val written: FileResult<Unit> = files.withIo(io) { _ -> writeAtomically(path, bytes) }
        _error.value = (written as? FileResult.Failure)?.let { "checklist not saved: ${it.error}" }
    }

    private companion object {
        const val MAX_BYTES: Long = 1L shl 20
    }
}
