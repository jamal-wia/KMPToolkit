package io.github.jamal_wia.kmptoolkit.sample.lab

/** One device row of the release checklist. */
public class ChecklistRow(public val id: String, public val text: String)

public enum class Verdict(public val label: String) {
    OPEN("-"),
    PASS("PASS"),
    FAIL("FAIL"),
    NOT_APPLICABLE("N/A"),
}

public data class ChecklistEntry(public val verdict: Verdict = Verdict.OPEN, public val note: String = "")

/** The device rows of the audio capture release, per platform: how to do each one with this screen. */
public object Checklist {
    public val rows: List<ChecklistRow> = listOf(
        ChecklistRow("A1", "16 kHz mono INT16 stream + WAV, 10 min: Compare says SAME VALUES, no loss"),
        ChecklistRow("A2", "48 kHz stereo FLOAT32 + FLAC + AAC + Opus: files play in the system player (Open)"),
        ChecklistRow("A3", "Rates 8000 / 11025 / 22050 / 44100 / 48000"),
        ChecklistRow("A4", "Start a recording in another app first, then here: MicrophoneBusy(null) or InputSilenced"),
        ChecklistRow("A5", "Call this phone from another one while recording, once with Stop and once with Continue"),
        ChecklistRow("A6", "Background with foreground service, KEEP_INPUT, screen off 30 min: no gap"),
        ChecklistRow("A7", "Start from background (delayed start): StartRefused or silenced"),
        ChecklistRow("A8", "Wired and USB headset plug/unplug, FOLLOW_SYSTEM and Stop"),
        ChecklistRow("A9", "Processing On/Off: read-back matches the audible effect"),
        ChecklistRow("A10", "Two-way: live player VoiceCommunication + AEC, echo audibly removed; pause, play a reply without a headset: loudspeaker"),
        ChecklistRow("A11", "Bluetooth SCO (API <= 30), LE/SCO (31+); built-in mic + BT output keeps A2DP music; API <= 30, HFP earbuds, reply while recording with echo cancellation: heard in the earbuds"),
        ChecklistRow("A12", "Overrun and timestamps: AudioLost events and capture times"),
        ChecklistRow("A13", "Monitoring latency: clap at the mic, record the monitor output with another device, read the offset"),
        ChecklistRow("A14", "Live player underrun count"),
        ChecklistRow("A15", "Separate process activity records; rotate mid-recording"),
        ChecklistRow("A16", "Device audio of a media app (a voice-call app stays silent), Separate and Mixed"),
        ChecklistRow("A17", "Pause 30 s and resume, RELEASE_INPUT then KEEP_INPUT: indicator off only with RELEASE_INPUT, the pause is not in the file"),
        ChecklistRow("A18", "Start on sound with pre-roll 2 s: a quiet room waits, speech starts it, the 2 s before are kept (tune dBFS)"),
        ChecklistRow("A19", "Split every 30 s, then at 500 KB: the parts play and join without a gap or a repeat"),
        ChecklistRow("I1", "Built-in mic, 10 min, 1 kHz tone: no gap, frequency 1 kHz +- 1%; Cancel x20 works"),
        ChecklistRow("I2", "Plug a wired headset mid-recording: InputChanged, no gap over one chunk"),
        ChecklistRow("I3", "Unplug it: InputChanged(BUILT_IN), recording continues"),
        ChecklistRow("I4", "USB-C mic of another rate, plug/unplug 20 times: restart under 2 s, gap reported, no crash"),
        ChecklistRow("I5", "AirPods connected: default input is the built-in mic; with BluetoothHeadset it is the AirPods"),
        ChecklistRow("I6", "Full-screen call: Interrupted, mic indicator off; a new recording works"),
        ChecklistRow("I7", "Banner-style call, declined: record whether an interruption fires"),
        ChecklistRow("I8", "Siri (side button): Interrupted"),
        ChecklistRow("I9", "While recording, leave the app: Settings > Developer > Reset Media Services; EngineDied; next one works"),
        ChecklistRow("I10", "Delete UIBackgroundModes from AudioLab/Info.plist, rebuild, 30 s in background: Interrupted(wasSuspended); restored: continues"),
        ChecklistRow("I11", "Log notification objects (iOS button) and call during a recording"),
        ChecklistRow("I12", "Record then play, play during recording: loudspeaker without a headset, AirPods stay in use"),
        ChecklistRow("I12a", "Echo cancellation on with AirPods and the built-in mic: the reported output matches what is heard"),
        ChecklistRow("I12b", "Built-in stereo, then a USB stereo interface: the second recording has two distinct channels"),
        ChecklistRow("I13", "Recording, then Play last WAV: recording continues, both audible"),
        ChecklistRow("I14", "Two recorders / recorder + player / app engine: releasing one keeps the others"),
        ChecklistRow("I15", "On a fresh install, deny the permission prompt: PermissionDenied, no session change"),
        ChecklistRow("I16", "Audio background mode, lock for 2 min: no gap, no interruption"),
        ChecklistRow("I17", "Broadcast of another app, 10 min: its extension files are complete; live reading in the foreground"),
        ChecklistRow("I18", "Voice processing On/Off and microphone-mode picker read-back"),
        ChecklistRow("I19", "Lock-screen recording to WAV"),
        ChecklistRow("I20", "Two-way with the live player on the shared engine: echo removed"),
        ChecklistRow("I21", "This app (tap): live player and file player (Play last WAV) are audible in Separate and in Mixed"),
        ChecklistRow("I22", "Pause 30 s and resume, RELEASE_INPUT then KEEP_INPUT: the session comes back, the pause is not in the file"),
        ChecklistRow("I23", "Broadcast with the app closed, then Share extension files: its own WAV and FLAC both play in full"),
        ChecklistRow("M1", "macOS Java Sound (JDK 21) record and play: run with -Paudiolab.jdk=21"),
        ChecklistRow("M2", "macOS native (JDK 22+) record with device switch events: use :sample:shared:runDistributable"),
        ChecklistRow("M3", "Process tap of a music app (14.2+), denied permission gives the silence event: use runDistributable, not run"),
        ChecklistRow("M4", "Voice processing two-way"),
        ChecklistRow("M5", "AAC file plays in QuickTime"),
        ChecklistRow("M6", "Change the input rate in Audio MIDI Setup while recording, then switch the default to a 44.1 kHz USB mic: recording continues"),
        ChecklistRow("M7", "Device audio with AirPods or a USB headset as output, unplug it: continues on the speakers or ends with an error, never hangs"),
        ChecklistRow("M8", "Mono request on a 2-input interface with the mic on input 2: it is heard"),
        ChecklistRow("M9", "30 min on battery, app hidden, display asleep: no gap (pmset -g assertions shows an audio assertion)"),
        ChecklistRow("M10", "Sleep and wake during a recording: a gap or a restart, never a hang"),
        ChecklistRow("M11", "Packaged app without the microphone usage key: PermissionDenied, no crash"),
        ChecklistRow("M12", "Intel Mac or x86_64 JDK under Rosetta: capture times are sane, unplugging the headphone jack is told"),
        ChecklistRow("M13", "Pause 30 s and resume, RELEASE_INPUT then KEEP_INPUT: audio continues, the pause is not in the file"),
        ChecklistRow("W1", "Windows Java Sound (JDK 21): run with -Paudiolab.jdk=21"),
        ChecklistRow("W2", "WASAPI capture + device events"),
        ChecklistRow("W3", "System loopback and process loopback (build >= 20348)"),
        ChecklistRow("W4", "Voice Capture DSP echo cancellation"),
        ChecklistRow("W5", "Media Foundation AAC file plays"),
        ChecklistRow("W6", "Pause 30 s and resume, RELEASE_INPUT then KEEP_INPUT: audio continues, the pause is not in the file"),
        ChecklistRow("L1", "Linux Java Sound (JDK 21): run with -Paudiolab.jdk=21"),
        ChecklistRow("L2", "PulseAudio/PipeWire capture + device events"),
        ChecklistRow("L3", "Monitor-source capture of system output"),
        ChecklistRow("L4", "FLAC and Opus files play in the system player"),
        ChecklistRow("L5", "Pause 30 s and resume, RELEASE_INPUT then KEEP_INPUT: audio continues, the pause is not in the file"),
    )

    /** One line per filled row: id, verdict, note, tab separated. Tabs and line breaks in a note become spaces. */
    public fun encode(device: String, entries: Map<String, ChecklistEntry>): String = buildString {
        appendLine("device\t${clean(device)}")
        for ((id, entry) in entries) {
            appendLine("$id\t${entry.verdict.name}\t${clean(entry.note)}")
        }
    }

    /** Reads [encode]'s text; lines it does not understand are skipped. */
    public fun decode(text: String): Pair<String, Map<String, ChecklistEntry>> {
        var device = ""
        val entries: MutableMap<String, ChecklistEntry> = mutableMapOf()
        for (line in text.lineSequence()) {
            val fields: List<String> = line.split('\t')
            if (fields.size == 2 && fields[0] == "device") {
                device = fields[1]
            } else if (fields.size == 3) {
                val verdict: Verdict = Verdict.entries.firstOrNull { it.name == fields[1] } ?: continue
                entries[fields[0]] = ChecklistEntry(verdict, fields[2])
            }
        }
        return device to entries
    }

    /** The report the owner sends back: every row, filled or not, under the device and platform. */
    public fun report(platform: String, device: String, entries: Map<String, ChecklistEntry>): String = buildString {
        appendLine("Audio Lab device checks")
        appendLine("platform: $platform")
        appendLine("device and OS build: $device")
        for (row in rows) {
            val entry: ChecklistEntry = entries[row.id] ?: ChecklistEntry()
            appendLine("${row.id} | ${entry.verdict.label} | ${entry.note} | ${row.text}")
        }
    }

    private fun clean(text: String): String = text.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
}
