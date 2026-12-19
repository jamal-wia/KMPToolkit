package io.github.jamal_wia.kmptoolkit.sample.lab

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackUsage
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio

private val RATES: List<Int> = listOf(8_000, 11_025, 16_000, 22_050, 44_100, 48_000, 96_000)

/** The Audio Lab: every device check of the audio capture release, done by tapping. */
@Composable
public fun AudioLabScreen(controller: LabController, modifier: Modifier = Modifier) {
    val settings: LabSettings by controller.settings.collectAsState()
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Audio Lab", style = MaterialTheme.typography.headlineSmall)
        Text(controller.platform.description, style = MaterialTheme.typography.bodySmall)
        Section("Recording") { Transport(controller) }
        Section("Level and stream") { Meter(controller) }
        Section("Request", initiallyOpen = false) { RequestForm(controller, settings) }
        Section("Input devices", initiallyOpen = false) { Devices(controller, settings) }
        Section("Players") { Players(controller) }
        Section("Platform") { controller.platform.Extras(controller) }
        Section("Result and files") { Results(controller) }
        Section("Support report", initiallyOpen = false) { Support(controller) }
        Section("Log") { Log(controller) }
        Section("Checklist", initiallyOpen = false) { ChecklistPanel(controller) }
    }
}

@Composable
private fun Section(title: String, initiallyOpen: Boolean = true, content: @Composable () -> Unit) {
    var open: Boolean by remember { mutableStateOf(initiallyOpen) }
    HorizontalDivider()
    TextButton(onClick = { open = !open }) {
        Text((if (open) "- " else "+ ") + title, style = MaterialTheme.typography.titleMedium)
    }
    if (open) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
public fun Buttons(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

@Composable
public fun Action(text: String, onClick: () -> Unit) {
    Button(onClick = onClick) { Text(text) }
}

@Composable
public fun Switch(text: String, on: Boolean, onChange: (Boolean) -> Unit) {
    FilterChip(selected = on, onClick = { onChange(!on) }, label = { Text(text) })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
public fun <T> Choice(title: String, options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Column {
        Text(title, style = MaterialTheme.typography.labelMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { option: T ->
                FilterChip(selected = option == selected, onClick = { onSelect(option) }, label = { Text(label(option)) })
            }
        }
    }
}

@Composable
private fun Field(title: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(value = value, onValueChange = onChange, label = { Text(title) }, singleLine = true)
}

@Composable
private fun Transport(controller: LabController) {
    val recorder: AudioRecorder by controller.recorder.collectAsState()
    val state by recorder.state.collectAsState()
    val elapsed by recorder.elapsed.collectAsState()
    val input by recorder.input.collectAsState()
    Text("Input: " + (input?.let { "${it.kind} ${it.device?.name.orEmpty()}, ${it.sampleRate ?: "?"} Hz" } ?: "none"))
    Text("$state", style = MaterialTheme.typography.bodySmall)
    Text("elapsed $elapsed", style = MaterialTheme.typography.bodyLarge)
    Buttons {
        Action("Permission") { controller.requestPermission() }
        Action("Prepare") { controller.prepare() }
        Action("Start") { controller.start() }
        Action("Start in 5 s") { controller.startLater(5) }
        Action("Pause") { controller.pause() }
        Action("Resume") { controller.resume() }
        Action("Stop") { controller.stop() }
        Action("Cancel") { controller.cancel() }
        Action("Cancel x20") { controller.cancelCycles() }
        Action("New recorder") { controller.releaseRecorder() }
        Action("2nd recorder: start") { controller.secondRecorderStart() }
        Action("2nd recorder: release") { controller.secondRecorderRelease() }
    }
}

@Composable
private fun Meter(controller: LabController) {
    val recorder: AudioRecorder by controller.recorder.collectAsState()
    val level: Float by recorder.level.collectAsState()
    val stats: StreamStats by controller.stats.collectAsState()
    val slow: Boolean by controller.slowCollector.collectAsState()
    LinearProgressIndicator(progress = { level }, modifier = Modifier.fillMaxWidth())
    Text(if (stats.silent) "SILENCE" else "sound")
    Text(
        "chunks ${stats.chunks}, position ${stats.position}, dropped ${stats.droppedFrames}, " +
            "tone ${stats.frequency ?: "-"} Hz, capture time ${stats.captureTimeNanos ?: "unknown"}, " +
            "processor chunks ${stats.processorChunks}",
        style = MaterialTheme.typography.bodySmall,
    )
    if (slow) {
        Text("slow reader: chunks ${stats.slowChunks}, dropped ${stats.slowDroppedFrames}")
    }
    Buttons {
        Switch("Slow second reader", slow) { controller.setSlowCollector(it) }
        Action("Compare stream with WAV") { controller.compareStream() }
    }
}

@Composable
private fun RequestForm(controller: LabController, settings: LabSettings) {
    val change: ((LabSettings) -> LabSettings) -> Unit = controller::change
    Choice("Sample rate", RATES, settings.sampleRate, { "$it" }) { rate -> change { it.copy(sampleRate = rate) } }
    Choice("Channels", listOf(1, 2), settings.channels, { "$it" }) { count -> change { it.copy(channels = count) } }
    Choice("Precision", SampleFormat.entries, settings.sampleFormat, { it.name }) { format ->
        change { it.copy(sampleFormat = format) }
    }
    Switch("Library resampler", settings.allowResampler) { on -> change { it.copy(allowResampler = on) } }
    Field("Chunk, ms", settings.chunkMillis) { text -> change { it.copy(chunkMillis = text) } }
    Choice("Sources", SourceMode.entries, settings.source, { it.label }) { mode -> change { it.copy(source = mode) } }
    val deviceOptions: List<String> = controller.platform.deviceOptions
    if (settings.source != SourceMode.MICROPHONE && deviceOptions.isNotEmpty()) {
        Choice("Device audio", deviceOptions.indices.toList(), settings.deviceOption, { deviceOptions[it] }) { index ->
            change { it.copy(deviceOption = index) }
        }
        Field("Process id (desktop process capture)", settings.processId) { text -> change { it.copy(processId = text) } }
    }
    Choice("Input", InputChoice.entries, settings.input, { it.label }) { choice -> change { it.copy(input = choice) } }
    if (settings.input == InputChoice.CONNECTED_HEADSET) {
        Choice("Headset priority", HeadsetOrder.entries, settings.headsetOrder, { it.label }) { order ->
            change { it.copy(headsetOrder = order) }
        }
    }
    Switch("Bluetooth: prefer high quality", settings.preferHighQuality) { on -> change { it.copy(preferHighQuality = on) } }
    Switch("Connected headset: stay with the one in use", settings.stayWithHeadset) { on -> change { it.copy(stayWithHeadset = on) } }
    Switch("Android Bluetooth: no call mode (experimental)", settings.avoidCallMode) { on -> change { it.copy(avoidCallMode = on) } }
    Choice("Input signal", InputSignal.entries, settings.inputSignal, { it.name }) { signal ->
        change { it.copy(inputSignal = signal) }
    }
    Field("Silence grace, ms", settings.silencedGraceMillis) { text -> change { it.copy(silencedGraceMillis = text) } }
    Text("Processing", style = MaterialTheme.typography.labelMedium)
    Buttons {
        Switch("Noise suppression", settings.noiseSuppression) { on -> change { it.copy(noiseSuppression = on) } }
        Switch("Echo cancel", settings.echoCancellation) { on -> change { it.copy(echoCancellation = on) } }
        Switch("Gain control", settings.gainControl) { on -> change { it.copy(gainControl = on) } }
        Switch("Voice isolation", settings.voiceIsolation) { on -> change { it.copy(voiceIsolation = on) } }
    }
    Text("Outputs", style = MaterialTheme.typography.labelMedium)
    Buttons {
        Switch("Live stream", settings.stream) { on -> change { it.copy(stream = on) } }
        Switch("WAV", settings.wav) { on -> change { it.copy(wav = on) } }
        Switch("AAC", settings.aac) { on -> change { it.copy(aac = on) } }
        Switch("FLAC", settings.flac) { on -> change { it.copy(flac = on) } }
        Switch("Opus", settings.opus) { on -> change { it.copy(opus = on) } }
        Switch("Processor", settings.processor) { on -> change { it.copy(processor = on) } }
        Switch("WAV synced", settings.syncedWav) { on -> change { it.copy(syncedWav = on) } }
    }
    Text("Policies", style = MaterialTheme.typography.labelMedium)
    Buttons {
        Switch("Continue after interruption", settings.continueAfterInterruption) { on ->
            change { it.copy(continueAfterInterruption = on) }
        }
        Switch("Stop on device loss", settings.stopOnDeviceLoss) { on -> change { it.copy(stopOnDeviceLoss = on) } }
        Switch("Pause keeps input", settings.keepInputOnPause) { on -> change { it.copy(keepInputOnPause = on) } }
        Switch("Start on sound", settings.startOnSound) { on -> change { it.copy(startOnSound = on) } }
        Switch("Monitoring", settings.monitoring) { on -> change { it.copy(monitoring = on) } }
        Switch("Monitoring needs headphones", settings.monitorNeedsHeadphones) { on ->
            change { it.copy(monitorNeedsHeadphones = on) }
        }
    }
    Choice(
        "Playback policy: built-in output",
        listOf<BuiltInOutput?>(null) + BuiltInOutput.entries,
        settings.builtInOutput,
        { it?.name ?: "No policy" },
    ) { output -> change { it.copy(builtInOutput = output) } }
    if (settings.builtInOutput != null) {
        Choice("Playback policy: other apps' audio", OtherAppsAudio.entries, settings.otherApps, { it.name }) { other ->
            change { it.copy(otherApps = other) }
        }
    }
    Switch("Privacy-sensitive", settings.privacySensitive) { on -> change { it.copy(privacySensitive = on) } }
    Switch("iOS: no interruptions from system alerts", settings.noSystemAlerts) { on -> change { it.copy(noSystemAlerts = on) } }
    Field("Pre-roll, s", settings.preRollSeconds) { text -> change { it.copy(preRollSeconds = text) } }
    Field("Trigger, dBFS", settings.triggerDbfs) { text -> change { it.copy(triggerDbfs = text) } }
    Field("Split every, s (empty: off)", settings.splitSeconds) { text -> change { it.copy(splitSeconds = text) } }
    Field("Split at, KB (empty: off)", settings.splitKilobytes) { text -> change { it.copy(splitKilobytes = text) } }
}

@Composable
private fun Devices(controller: LabController, settings: LabSettings) {
    val inputs by controller.inputs.collectAsState()
    val devices by inputs.devices.collectAsState()
    if (devices.isEmpty()) Text("No devices listed.")
    devices.forEach { info ->
        val picked: Boolean = settings.input == InputChoice.DEVICE && settings.pickedDevice == info.id.value
        FilterChip(
            selected = picked,
            onClick = { controller.pickDevice(info) },
            label = { Text("${info.name ?: info.id.value} (${info.kind}, in=${info.isInput}, rates=${info.sampleRates})") },
        )
    }
    Action("System microphone mode picker") { controller.showMicrophoneModePicker() }
}

@Composable
private fun Players(controller: LabController) {
    val feed: LiveFeed by controller.feed.collectAsState()
    val usage: LivePlaybackUsage by controller.liveUsage.collectAsState()
    val focus: OtherAppsAudio? by controller.liveFocus.collectAsState()
    Choice("Live player usage", LivePlaybackUsage.entries, usage, { it.name }) { controller.setLiveUsage(it) }
    Choice("Other apps (live player)", listOf(null) + OtherAppsAudio.entries, focus, { it?.name ?: "BY_USAGE" }) { controller.setLiveFocus(it) }
    Choice("Live player feed", LiveFeed.entries, feed, { it.label }) { controller.setFeed(it) }
    Buttons {
        Action("Tone into live player") { controller.playTone() }
        Action("Play last WAV") { controller.playLastWav() }
        Action("Release players") { controller.releasePlayers() }
    }
}

@Composable
private fun Results(controller: LabController) {
    val result by controller.result.collectAsState()
    val current = result ?: return Text("No finished recording yet.")
    Text(
        "frames ${current.frames}, duration ${current.duration}, lost ${current.lostFrames}, ${current.format}",
        style = MaterialTheme.typography.bodySmall,
    )
    current.files.forEach { file ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { controller.open(file.path) }) { Text("Open") }
            Text(
                "${file.output.value} track ${file.track} part ${file.part}: frames ${file.frames}, " +
                    "complete ${file.complete}, error ${file.error}\n${file.path}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun Support(controller: LabController) {
    val report: String by controller.report.collectAsState()
    Action("Ask what this request supports") { controller.askSupport() }
    Text(report, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Log(controller: LabController) {
    val lines: List<String> by controller.log.collectAsState()
    Buttons {
        Action("Clear") { controller.clearLog() }
        Action("Export log") { controller.exportLog() }
    }
    lines.asReversed().take(SHOWN_LINES).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
}

private const val SHOWN_LINES: Int = 80

@Composable
private fun ChecklistPanel(controller: LabController) {
    val entries: Map<String, ChecklistEntry> by controller.checklist.collectAsState()
    val device: String by controller.device.collectAsState()
    Field("Device and OS build", device) { controller.setDevice(it) }
    Action("Export results") { controller.exportChecklist() }
    Checklist.rows.forEach { row: ChecklistRow ->
        val entry: ChecklistEntry = entries[row.id] ?: ChecklistEntry()
        Text("${row.id}  ${row.text}", style = MaterialTheme.typography.bodyMedium)
        Buttons {
            listOf(Verdict.PASS, Verdict.FAIL, Verdict.NOT_APPLICABLE).forEach { verdict: Verdict ->
                Switch(verdict.label, entry.verdict == verdict) { on ->
                    controller.setEntry(row.id) { it.copy(verdict = if (on) verdict else Verdict.OPEN) }
                }
            }
        }
        if (entry.verdict != Verdict.OPEN || entry.note.isNotEmpty()) {
            Field("${row.id} observation", entry.note) { text -> controller.setEntry(row.id) { it.copy(note = text) } }
        }
    }
}
