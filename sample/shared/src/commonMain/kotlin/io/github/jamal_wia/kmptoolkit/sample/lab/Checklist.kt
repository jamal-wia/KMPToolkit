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
        ChecklistRow("A2", "48 kHz stereo FLOAT32 + FLAC + AAC + Opus: files play in the system player"),
        ChecklistRow("A3", "Rates 8000 / 11025 / 22050 / 44100 / 48000: each records or a typed error"),
        ChecklistRow("A4", "Another app records first, then here, and in reverse: MicrophoneBusy or InputSilenced"),
        ChecklistRow("A5", "Call this phone while recording, with Stop and with Continue (also Android 9-)"),
        ChecklistRow("A5a", "Tone into live player, then take a call: paused, Interrupted, no auto-resume"),
        ChecklistRow("A6", "Foreground service, Pause keeps input, screen off 30 min: no gap"),
        ChecklistRow("A7", "Start in 5 s and leave the app, no service: StartRefused or InputSilenced"),
        ChecklistRow("A8", "Wired and USB headset plug/unplug, follow and Stop on device loss"),
        ChecklistRow("A9", "Processing toggles: Support report and read-back match the audible effect"),
        ChecklistRow("A10", "Two-way with echo cancel: echo removed, five replies without a gap"),
        ChecklistRow("A11", "Bluetooth headset (API 30- and 31+): headset mic, first word kept, BT output stays stereo"),
        ChecklistRow("A11a", "After stopping and releasing: calls and music sound normal"),
        ChecklistRow("A12", "Heavy load: losses are AudioLost with a position; 10 min unloaded: none"),
        ChecklistRow("A13", "Monitoring latency with wired headphones (clap); refused without headphones"),
        ChecklistRow("A14", "Loop the stream 5 min: note the underrun count"),
        ChecklistRow("A15", "Separate process activity records; rotate mid-recording"),
        ChecklistRow("A16", "Device audio of a media app (a voice-call app stays silent), Separate and Mixed"),
        ChecklistRow("A16a", "Stop screen capture from the notification: ProjectionStopped, files finished"),
        ChecklistRow("A17", "Pause 30 s, without and with Pause keeps input: indicator off only without"),
        ChecklistRow("A18", "Start on sound, pre-roll 2 s: waits in a quiet room, keeps the 2 s before speech"),
        ChecklistRow("A19", "Split every 10 s, then at 500 KB (also API 24-25): parts play and join"),
        ChecklistRow("A20", "Fresh install, deny the permission: PermissionDenied"),
        ChecklistRow("A21", "Playback policy: loudspeaker, earpiece, headsets, classic BT earbuds in a two-way recording"),
        ChecklistRow("A22", "Playback policy, other apps STOP, DUCK, MIX while music plays"),
        ChecklistRow("A23", "Live player audio focus: each value with music, a call with MIX"),
        ChecklistRow("A24", "Privacy-sensitive (Android 11); the system privacy record names the tag audioLab (Android 12)"),
        ChecklistRow("A25", "Input devices list: microphones only, built-ins told apart, headsets listed"),
        ChecklistRow("A26", "Connected headset: wired and USB in and out mid-recording; one file, input line follows"),
        ChecklistRow("A27", "Connected headset: Bluetooth on and off mid-recording (also before Prepare, and API 30-)"),
        ChecklistRow("A28", "Connected headset: wired and Bluetooth at once, each removed; then Bluetooth first"),
        ChecklistRow("A29", "Connected headset: switch headsets during a pause, then resume; calls and music fine after"),
        ChecklistRow("A30", "Connected headset that stays: a preferred headset does not take over"),
        ChecklistRow("A31", "Slow Bluetooth link: taken after a retry, no flapping"),
        ChecklistRow("A32", "Bluetooth without call mode: what records and where other apps play"),
        ChecklistRow("A33", "Input signal STANDARD sounds like 7.0"),
        ChecklistRow("A34", "Silence grace: a short silencing does not end the recording"),
        ChecklistRow("A35", "No screen freeze when a headset connects"),
        ChecklistRow("I1", "Built-in mic, 10 min, 1 kHz tone: no gap, 1 kHz +- 1%; Cancel x20 works"),
        ChecklistRow("I2", "Plug a wired headset mid-recording: InputChanged, no gap over one chunk"),
        ChecklistRow("I3", "Unplug it: InputChanged to built-in, recording continues"),
        ChecklistRow("I4", "USB-C mic of another rate, plug/unplug 20 times: restart under 2 s, gap reported"),
        ChecklistRow("I4a", "Stereo USB input: two different channels"),
        ChecklistRow("I4b", "Interface with 4 or more channels: records, deviceChannelCount right"),
        ChecklistRow("I5", "AirPods: default input is the built-in mic; with Bluetooth headset it is the AirPods"),
        ChecklistRow("I6", "Full-screen call: Interrupted, indicator off; a new recording works"),
        ChecklistRow("I6a", "Continue after interruption, This app (tap) + Play last WAV, call: both resume"),
        ChecklistRow("I7", "Banner-style call, declined: note whether an interruption fires"),
        ChecklistRow("I8", "Siri (side button): Interrupted"),
        ChecklistRow("I9", "Reset Media Services while recording: EngineDied, next one works"),
        ChecklistRow("I10", "Without the audio background mode: Interrupted(wasSuspended); with it: continues"),
        ChecklistRow("I11", "Log audio notifications, then call during a recording"),
        ChecklistRow("I12", "No headset: playback on loudspeaker; AirPods keep playing during a recording"),
        ChecklistRow("I12a", "Echo cancel with AirPods and built-in mic: reported output matches what is heard"),
        ChecklistRow("I12b", "Built-in stereo, then a USB stereo interface: two distinct channels"),
        ChecklistRow("I13", "While recording, Play last WAV: recording goes on, both audible"),
        ChecklistRow("I14", "Recorder + player, second recorder, app engine: releasing one keeps the others"),
        ChecklistRow("I15", "Fresh install, deny the permission: PermissionDenied, other audio unchanged"),
        ChecklistRow("I16", "Lock for 2 min while recording: no gap, no interruption"),
        ChecklistRow("I16a", "Lock with Split every 20 s, unlock after 2 min: every part is complete"),
        ChecklistRow("I17", "Broadcast another app 10 min: extension files complete, live reading in foreground"),
        ChecklistRow("I17a", "Broadcast with a silent minute, then Broadcast: mixed: times stay right"),
        ChecklistRow("I18", "Voice processing On/Off and system microphone-mode picker read-back"),
        ChecklistRow("I18a", "Monitoring with wired headphones: note latency, stops on removal"),
        ChecklistRow("I19", "Lock-screen recording to WAV: complete and readable"),
        ChecklistRow("I19a", "Opus and AAC play in another player at the right length"),
        ChecklistRow("I20", "Two-way on the shared engine: echo removed"),
        ChecklistRow("I20a", "VoiceCommunication player alone: no microphone indicator"),
        ChecklistRow("I20b", "Record 16000 with echo cancel, then 48000 Tone into live player: no hang"),
        ChecklistRow("I21", "This app (tap): live and file player audible, Separate and Mixed, no glitch"),
        ChecklistRow("I22", "Pause 30 s, without and with Pause keeps input: session comes back"),
        ChecklistRow("I23", "Broadcast with the app closed, then Share extension files: WAV and FLAC play"),
        ChecklistRow("I24", "iPad: close the cover while recording: BuiltInMicrophoneMuted (N/A on iPhone)"),
        ChecklistRow("I25", "Playback policy: earpiece and STOP, DUCK, MIX with other apps"),
        ChecklistRow("I26", "Start during a call, and from the background: StartRefused with the reason"),
        ChecklistRow("I27", "Loop the stream 5 min on AirPods: no dropout"),
        ChecklistRow("I28", "Connected headset: wired and USB-C in and out mid-recording; one file, input line follows"),
        ChecklistRow("I29", "Connected headset: AirPods on and off mid-recording; A2DP-only speaker stays stereo"),
        ChecklistRow("I30", "Connected headset: wired and AirPods at once, each removed; then Bluetooth first"),
        ChecklistRow("I31", "Connected headset: switch headsets during a pause, then resume"),
        ChecklistRow("I32", "Connected headset that stays: AirPods keep recording"),
        ChecklistRow("I33", "Input signal STANDARD against AUTO"),
        ChecklistRow("I34", "Music on, record, Play last WAV, release the players: the music returns then"),
        ChecklistRow("I35", "Play last WAV during a call: refused, not an error; plays after the call"),
        ChecklistRow("I36", "Banner calls, no system alerts: recording goes on while ringing, unless answered"),
        ChecklistRow("I37", "Screen locked: unload between two tracks, the next one plays; music returns in app"),
        ChecklistRow("I38", "Own video app: music goes on at prepare, stops at play, returns after unload"),
        ChecklistRow("I39", "Own video app, in a call: prepare works, play refused, plays after the call"),
        ChecklistRow("M1", "Java Sound (JDK 21) record and play; denied mic reports InputSilenced"),
        ChecklistRow("M1a", "Unplug a USB mic or headset while recording and while the live player drains"),
        ChecklistRow("M1b", "Bluetooth headset: start recording while the live player plays, no false loss"),
        ChecklistRow("M1c", "Packaged app: allow the permission prompt after 10 s; on another run deny it"),
        ChecklistRow("M2", "Native (packaged app): switch default input, plug and unplug"),
        ChecklistRow("M2a", "Request 16000 on 48000 hardware, 1 kHz tone: right file and deviceSampleRate"),
        ChecklistRow("M3", "Device audio of a music app (packaged, 14.2+); denied gives silence"),
        ChecklistRow("M3a", "Device audio with a USB headset or AirPods output: no mic indicator"),
        ChecklistRow("M3b", "Device audio with nothing playing: stop after 2 s stops at once"),
        ChecklistRow("M4", "Voice processing two-way: echo removed"),
        ChecklistRow("M4a", "Record 16000, then 48000 Tone into live player: both run or typed error"),
        ChecklistRow("M4b", "Voice processing with a picked USB mic: that one records"),
        ChecklistRow("M5", "AAC and Opus files play"),
        ChecklistRow("M6", "Change the input rate in Audio MIDI Setup, then default to a 44.1 kHz USB mic"),
        ChecklistRow("M7", "Device audio with AirPods or USB output, unplug it: continues or errors, no hang"),
        ChecklistRow("M8", "Mono request, mic on input 2 of a 2-input interface: it is heard"),
        ChecklistRow("M9", "30 min on battery, app hidden, display asleep: no gap"),
        ChecklistRow("M10", "Sleep and wake, Stop then Continue: told as wasSuspended, never a hang"),
        ChecklistRow("M11", "Packaged app without the usage key: PermissionDenied, no crash"),
        ChecklistRow("M12", "Intel Mac or Rosetta JDK: capture times sane, jack unplug told"),
        ChecklistRow("M13", "Pause 30 s, without and with Pause keeps input: audio continues"),
        ChecklistRow("M14", "Monitoring: wired jack works and stops on unplug; speaker refused"),
        ChecklistRow("W1", "Java Sound (JDK 21) record and play"),
        ChecklistRow("W2", "Native: change the default input and unplug it: goes on, same format"),
        ChecklistRow("W2a", "16000 on a 48000 device, 1 kHz tone 10 min: no false losses"),
        ChecklistRow("W3", "Whole system and process-id device audio (also build 19041-20347)"),
        ChecklistRow("W4", "Voice processing two-way: echo removed"),
        ChecklistRow("W4a", "During W4 change default output and plug another mic; then 10 s of silence"),
        ChecklistRow("W5", "AAC and Opus files play (N editions: AAC unsupported)"),
        ChecklistRow("W6", "Pause 30 s, without and with Pause keeps input: audio continues"),
        ChecklistRow("W7", "Sleep/wake, Stop then Continue: told as suspended; does an idle PC stay awake"),
        ChecklistRow("W8", "Other apps keep their volume while recording (no 80% ducking)"),
        ChecklistRow("W9", "Change Default Format or restart Windows Audio while recording: reopens"),
        ChecklistRow("W10", "No processing: driver effects off in the file, report matches"),
        ChecklistRow("W11", "Bluetooth headset records without a false stall; device kinds right"),
        ChecklistRow("W12", "Microphone privacy switch off: PermissionDenied or silence reported"),
        ChecklistRow("W13", "Unplug a USB headset while recording and while the live player drains"),
        ChecklistRow("W14", "Monitoring: wired jack works and stops on unplug; speakers refused"),
        ChecklistRow("L1", "Java Sound (JDK 21): record, play; switch default input, pick a held device"),
        ChecklistRow("L2", "Native PulseAudio/PipeWire: switch the default input, note rate and channels"),
        ChecklistRow("L2a", "Pick a USB device, record, unplug it: loss reported"),
        ChecklistRow("L3", "Whole-system capture follows a new default output, also after unplugging"),
        ChecklistRow("L4", "FLAC and Opus files play in the system player"),
        ChecklistRow("L5", "Pause 30 s, without and with Pause keeps input: audio continues"),
        ChecklistRow("L6", "Sleep and wake, Stop then Continue: told as suspended"),
        ChecklistRow("L7", "Bluetooth headset: HSP records, A2DP is InputUnavailable; with live player"),
        ChecklistRow("L8", "Wired headphones: monitoring works, stops when pulled; speakers refused"),
        ChecklistRow("L9", "Restart the sound server while recording: EngineDied"),
        ChecklistRow("L10", "Flatpak or Snap with the audio grant records; without it a typed error"),
        ChecklistRow("L11", "Unplug a USB headset while the live player drains"),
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
