# kmptoolkit-audio-recorder — Platform notes

What the consuming app declares, and what each platform really does. Setup snippets are in
[getting started](02-getting-started.md#2-set-up-your-app-per-platform).

## Permissions and manifest entries — your responsibility

The module declares none and requests none (desktop macOS with the native host, JDK 22+, excepted: `prepare()` asks
while the permission is undecided).

| Platform | What | For |
|---|---|---|
| Android | `RECORD_AUDIO` (runtime) | every recording, device audio included |
| Android | `MODIFY_AUDIO_SETTINGS` | communication mode and the Bluetooth headset microphone have no effect without it |
| Android | foreground service of type `microphone` / `mediaProjection` | background recording (start it while the app is visible) / device audio (Android 10+) |
| iOS | `NSMicrophoneUsageDescription` | the microphone; without it the app is terminated |
| iOS | `UIBackgroundModes` `audio` | recording in the background or with the screen locked |
| iOS | App Group on app and extension | broadcast audio |
| macOS JVM | `NSMicrophoneUsageDescription`, `NSAudioCaptureUsageDescription`, hardened runtime `audio-input` entitlement, `com.apple.security.device.microphone` in the App Sandbox | microphone, device audio |
| Windows JVM | the desktop-apps microphone privacy switch | the microphone |
| Linux JVM in Flatpak | `--socket=pulseaudio` | microphone, device audio, playback |
| Linux JVM in Snap | the `audio-record` plug; `audio-playback` for playback | the microphone; playback |

## Formats

| | Android (min API 24) | iOS | Desktop JDK 21 | macOS / Windows JDK 22+ | Linux |
|---|---|---|---|---|---|
| Live stream, WAV, FLAC | yes | yes | yes | yes | yes |
| AAC (`.m4a`) | yes | yes, AAC rates, up to 2 channels | no | yes, up to 2 channels | no |
| Opus (`.opus`) | API 29+ | yes, 8/12/16/24/48 kHz, up to 2 channels | with `-opus`, same rates, up to 2 channels | with `-opus` | with `-opus` |

The AAC rates on iOS are 8, 11.025, 12, 16, 22.05, 24, 32, 44.1 and 48 kHz. A rate or channel count the iOS encoder
does not take is `UnsupportedCodec` at `prepare`; ask `AudioInputs.support` first.

"with `-opus`" means with the optional artifact
[`kmptoolkit-audio-recorder-opus`](../kmptoolkit-audio-recorder-opus/01-overview.md) passed to
`createAudioRecorder(encoders = listOf(OpusEncoding))`; without it desktop refuses `Codec.Opus` with
`OPTIONAL_MODULE_MISSING`. There it honours the bit rate, the application and the complexity.

There is no AAC on Linux (`PLATFORM_CANNOT`): the system has no AAC encoder to call, and shipping one would put the
AAC patent licence on every application. Use `Codec.Opus` (with the artifact above) or `Codec.Flac`.

M4A is written by the platform muxer to its path and is not readable if the process dies. WAV, FLAC and Opus files are
written as the audio arrives.

## Android

- Capture is `AudioRecord`; float is tried first, then 32-bit, 24-bit and 16-bit as the version allows (with echo
  cancellation or noise suppression 16-bit is tried first, whatever is asked; `ActualFormat.capturePrecision` says what
  was opened). The rate is the
  requested one; with `ALLOW_LIBRARY_RESAMPLER`, 48 or 44.1 kHz is opened when it is refused and converted.
  `ActualFormat.deviceSampleRate` is reported from API 29 and is `null` below.
- Processing is off by default: the source is `UNPROCESSED` where supported, otherwise `VOICE_RECOGNITION`. Noise
  suppression or echo cancellation use `VOICE_COMMUNICATION`. Voice isolation is `PLATFORM_CANNOT`. `OpusApplication`
  is ignored. `UNPROCESSED` records at a markedly lower level than the other sources.
- **Which source opened (`RecordingRequest.inputSignal`, `ActualInput.signal`).** `InputSignal.AUTO`, the default, picks
  the source as above and reports it: `UNPROCESSED` is `RAW`, `VOICE_RECOGNITION` is `SPEECH`, `VOICE_COMMUNICATION`
  is `COMMUNICATION`. A device that declares `UNPROCESSED` and cannot open it records from `VOICE_RECOGNITION` under
  `AUTO`, and then says `SPEECH`, never `RAW`. `RAW` opens `UNPROCESSED` and `SPEECH` opens `VOICE_RECOGNITION`, and
  nothing else, and `STANDARD` opens `MIC` (reported `STANDARD`), whose tuning and level are the device maker's: a device that does not declare `UNPROCESSED` refuses `RAW` with `UnsupportedCaptureOption(INPUT_SIGNAL,
  HARDWARE_ABSENT)` (`SupportReport.inputSignals` says so in advance), one that declares it and cannot build the
  record refuses with `PLATFORM_CANNOT`. Neither is combined with a feature asked `ON` (echo cancellation and noise
  suppression need the communication source, gain control an effect on top): `UnsupportedProcessing(feature,
  COMBINATION_NOT_OFFERED)`; asked `IF_AVAILABLE` they are left off. A request of device audio alone has no
  microphone signal to choose. The signal is read again after a pause that released the input: a record rebuilt on
  another source (only possible under `AUTO`) is told with `InputChanged`.
- **What the read-back can tell.** Vendors may process in the audio HAL or DSP, which Android neither lists nor lets an
  app switch off. A feature is `OFF` only where the source cannot carry it (all three on `UNPROCESSED`, noise
  suppression and gain control on `VOICE_RECOGNITION`), `ON` when the effect or, from API 29, the running recording
  says so, and `UNKNOWN` otherwise. For the same reason echo cancellation and noise suppression are not refused when
  the device lists no effect: `support` answers `Unknown` for a feature without one. Gain control alone records from
  `VOICE_RECOGNITION`, so without the effect it is refused as `HARDWARE_ABSENT`.
- **Echo cancellation needs the far end as a call.** Many devices remove only what is played with
  `USAGE_VOICE_COMMUNICATION` while the audio mode is `MODE_IN_COMMUNICATION`. The live player with
  `LivePlaybackUsage.VOICE_COMMUNICATION` does both; another player must do the same, or the recording reports echo
  cancellation and still holds the echo. A recording from `VOICE_COMMUNICATION` holds that mode itself while it is
  started (not while paused), so a player that pauses between replies does not switch it under the recording.
- The device list has microphones only (radio, telephony and loopback inputs are left out). Built-in microphones carry
  their position in the name where Android tells it (API 28+), and `BuiltIn` takes the bottom one.
- `captureTimestamps` is `Unknown`: some devices have no capture position, and their chunks carry no capture time.
- Input selection includes Bluetooth; `preferHighQuality` has no effect. A Bluetooth headset whose input is not listed
  when recording opens is not pinned, so its removal is not reported as a lost device.
- **Bluetooth headset:** `prepare` waits up to 4 seconds (or the timeout of an `InputStart`) for the link (the communication device from API 31, plus the
  call link for a classic headset; the SCO link below 31) and otherwise fails with
  `InputUnavailable(HARDWARE_ABSENT)`. If the platform tells only one of the two signals of a classic headset, that
  one is accepted after the wait. The route stays held over a pause that releases the input, and the mode is asked for
  again on resume, as Android 12 and newer set aside the mode of an app that plays and records nothing.
- **Communication device (API 31+):** the library remembers the communication device in force before its first request.
  When the last holder releases it withdraws its own request and restores the mode, and puts that earlier device back
  if it was an external one (a headset, a wired, USB, Bluetooth or BLE device, a hearing aid), is still available and
  nobody routed elsewhere meanwhile. A built-in device (earpiece, speaker) or none is not requested: the request is
  cleared and the system routes by itself again, so a headset that connects later is followed. After a foreign change
  the request is cleared as well and nothing is put back over the other party's choice. The platform names the route in
  force without telling an app's request from the system's own choice, so an external device the system had routed by
  itself is requested explicitly once at the end; set the route you want after the recording if that matters.
- **Below API 31 a killed process leaves the speakerphone switch as the recording set it.** `AudioManager`'s
  speakerphone switch is global there, and the library writes it only while the call mode is held with no headset
  connected: by a recording that asks echo cancellation or noise suppression (the communication source, started and not
  paused) and by a live player with `LivePlaybackUsage.VOICE_COMMUNICATION`, with the built-in output of the wish
  (`LOUDSPEAKER` writes `true`, `EARPIECE` writes `false`). A recording without those features, and any recording with a
  headset connected, never touches it. The switch is put back once, at the last release, and only if nobody else
  changed it meanwhile; a process that dies before that leaves nothing that restores it (the same holds for the SCO
  switch of a classic Bluetooth headset), and a later call may start on the loudspeaker. What an app can do: avoid
  echo cancellation and noise suppression below API 31 where a headset is not certain, use
  `PlaybackPolicy(BuiltInOutput.EARPIECE)` so that the value left behind is `false`, the usual one, or set
  `audioManager.isSpeakerphoneOn = false` itself when it starts after an unclean exit and no call is under way.
- Device audio: API 29+, a `MediaProjection` per session. Only `MEDIA`, `GAME` and `UNKNOWN` usages can be captured;
  apps that opt out are silent; voice calls are never captured. The common `DeviceAudioScope` sources are refused.
- One microphone owner per **process**: a recording in another process of your app (a `android:process` service) counts
  as another app (`MicrophoneBusy(null)` below API 29, silencing from API 29).
- On API 24 to 28 a phone call is seen from the audio mode, looked at twice a second while audio is read: it is
  `AudioSessionInterrupted`, handled by the `phoneCall` rule. With `CONTINUE`, nothing of the call is recorded:
  its time is reported as lost audio. The first half second of a ringing call may still be in the recording. Not seen
  during a pause that released the input.
- From API 29 a silenced input is a phone call's (`phoneCall` rule) where `AudioManager.mode` says a call of the phone
  is on or ringing; it needs no permission. A VoIP call of another app is not told from any other app.
- A headset whose link drops counts as a lost input at once, not after the time it is given to come back: under a
  `PAUSE` rule the phone's microphone must not go on listening unasked.
- Silencing is detected from API 29; on 24 to 28 a silenced recording is simply silent. A start refused by the system
  is `StartRefused(UNKNOWN)`, never `BACKGROUND_RESTRICTED`; a silenced start shows as `InputSilenced`. Below API 29 a
  microphone that does not record after start is `MicrophoneBusy(null)`.
- An overrun (a recording read too slowly) is detected from the platform's frame position and reported as lost audio.
  The length is a lower bound, short by at most what was waiting when the recording started, and the position is exact
  only to the platform buffer (half a second or more). Where the platform gives no timestamp nothing is detected.
- The silencing monitor is best effort: a device that refuses to register it records as below API 29.
- Device and routing changes are heard on one background thread of the library, never on the main looper: what answers
  them (device lists, the call mode, the communication device) can take long on some devices.
- Monitoring takes mono or stereo. No foreground service or wake lock is created.
- **Call mode with a Bluetooth headset (`callMode`).** `HOLD`, the default, sets `MODE_IN_COMMUNICATION` with the
  headset request. `BluetoothCallMode.AVOID` sends the request without it (Android 12+: `setCommunicationDevice`; below:
  `startBluetoothSco`) so that other apps are not moved to the call path. Whether the link comes up and the record is
  routed to the headset without the mode depends on the Android version and the device maker; the platform may apply
  such a request only while the app has active audio (so it may not come up before `start`), and an app that owns the
  mode wins. A headset that does not come up is handled as any failed one; a classic one counts as up only with its
  call link, an LE one as soon as it is the communication device. Echo cancellation and noise suppression still take
  the mode. iOS and desktop ignore the value.
- `InputSelection.ConnectedHeadset`: `WIRED` is the headset jack (`TYPE_WIRED_HEADSET`), `USB` a USB headset or
  microphone, `BLUETOOTH` an LE headset before a classic one. A cable is taken as the preferred device; a Bluetooth
  headset asks for the communication device and mode (below Android 12: SCO) through the same shared owners as
  `BluetoothHeadset`, only while it is the chosen source, and they are given back when it leaves, a higher kind takes
  over or the recording stops; a pause keeps them. With `HeadsetSwitching.STAY_WITH_CURRENT` a headset that records
  is kept while it is listed (a classic one also when an LE one appears), a link that drops is waited for as usual. The link is waited for at most 4 s without holding the recording (a
  classic headset needs its call link up, being routed is not enough). A link that goes down (its call button, another
  app taking the communication device) is waited for another 4 s while the cable or phone records. A headset whose link
  was refused or did not come up or back is left alone until it reconnects, a releasing pause ends or a silencing (a
  call) is over. One whose link never came up (not refused, only slow) is also asked for again 10 s and then 30 s
  after being given up, so that a late link is still used; a retry waits while another link is held, the recording is
  paused or the input silenced. A link that was up and was lost is not asked for again.
  Under an `inputLost` of `PAUSE` or `STOP` a headset that leaves the list is lost at once. A link that drops while its
  headset stays listed is given half a second to be told apart from a call: where a call is on or the input is silenced,
  `phoneCall` or `audioTaken` rules and nothing is lost unless the link then fails to come back, for which it has the
  whole wait again once the call or silencing is over. A link that drops
  during a pause is no loss.
  Explicit `BluetoothHeadset` without an `InputStart` waits 4 s once and fails `prepare`; give it
  `WaitOrFail(timeout)` for a slow headset.
  Where Bluetooth is not in the list, or no headset is held, the built-in output is requested while the
  call mode is held, so that echo cancellation does not move the call to a headset; an LE headset is left to a live
  `VoiceCommunication` player that is using it.
  While it is up, the whole app's call audio and, on most devices, its media output move to the headset in call
  quality.
- **Playback (`RecordingRequest.playback`).** Without a policy the recording behaves as `PlaybackPolicy()`: a recording
  with echo cancellation or noise suppression holds the call mode, in which the system would play the reply from the
  earpiece, so the loudspeaker is requested when no headset is connected; and a transient audio focus pauses other
  apps' audio (not for a recording of device audio, which it would silence). A refusal of either default is ignored; a
  refusal of a required wish is `StartRefused(SESSION_REFUSED)`.
  - `builtInOutput` applies while anything of the suite holds the call mode, the recording itself or a
    `VoiceCommunication` live player, from `prepare` until the recording ends. So a reply played while the recording is
    paused (half duplex) comes out of it too. Once the recording has ended, a player alone follows its own
    `LivePlaybackConfig.builtInOutput` (the loudspeaker by default). It does not move media-usage players, and is not applied with `InputSelection.BluetoothHeadset`.
  - With a wired, USB or LE Audio headset or a hearing aid connected, the system uses that headset. With classic
    Bluetooth earbuds connected, their call link is requested: the reply plays in them in **call quality** (narrowband
    or wideband mono), and the system may take their microphone for the recording. For music quality, do not use echo
    cancellation or noise suppression. `OutputChanged` and `InputChanged` tell which microphone and output
    the device then uses.
  - `LOUDSPEAKER` needs nothing otherwise; `EARPIECE` needs the recording's own call mode
    (`COMBINATION_NOT_OFFERED` without it) and an earpiece (`HARDWARE_ABSENT`).
  - If the system refuses the earbuds' call link, the built-in output of the policy is used instead.
  - Below API 31 the speakerphone and the SCO switch are global. They are put back once, at the end, each only if
    nobody else has changed it meanwhile. If the process is killed while recording, **the phone
    stays as switched** (a later call may start on the loudspeaker) until something else sets it.
  - `STOP` (a permanent focus gain, so others do not come back), `PAUSE` (a transient one) and `DUCK` hold the audio
    focus from `prepare` until the recording ends, released by a pause with
    `RELEASE_INPUT`. The suite's players share that request and go on; a player of your own that handles audio focus
    sees another application's request. They are not offered for a recording of device audio, which they would
    silence. `MIX` asks for no focus.
  - A refusal by the system is `StartRefused(SESSION_REFUSED)`.
- `privacySensitive = true` sets `AudioRecord.Builder.setPrivacySensitive` on the microphone record (API 30; not for
  device audio alone). On iOS it is answered as supported, since no other app records beside yours there; desktop refuses
  it.
- `createAudioRecorder(context, attributionTag = ...)` builds the records in an attribution context of that tag
  (API 31; ignored before). Declare it with `<attribution android:tag="..." android:label="..."/>` in your manifest: an
  undeclared tag throws `IllegalArgumentException` from the factory.
- `PreparedRecording.output` and `OutputChanged`: from API 31 the communication device while the call mode is held;
  otherwise from API 33 where media goes; `null` elsewhere.
- **Monitoring is not low latency.** It goes through `AudioRecord` and `AudioTrack` at the recording rate (the fast
  output path needs the device rate): expect roughly 80 to 200 ms with a wired or USB headset and 200 to 300 ms or
  more over Bluetooth A2DP or LE, which counts as headphones. Fit for checking what is recorded, not for singing to.

## iOS

- Capture runs on an `AVAudioEngine` shared with the suite's players, and one coordinator owns the `AVAudioSession`
  (`managesAudioSession = false` leaves it to you). Mode is `measurement` without processing, `voiceChat` with it.
- **Input signal.** `ActualInput.signal` is `RAW` in the measurement mode, `COMMUNICATION` in the voice-chat mode, and
  `UNKNOWN` with `managesAudioSession = false` (the mode is yours). `InputSignal.RAW` is offered while the library holds
  the session and refuses a feature asked `ON` next to it (they switch the mode); `InputSignal.STANDARD` is the session
  mode `default` (reported `STANDARD`) under the same two conditions; `InputSignal.SPEECH` is refused
  with `UnsupportedCaptureOption(INPUT_SIGNAL, PLATFORM_CANNOT)`, since no session mode is tuned for speech recognition
  instead of the measurement one. The behaviour of the session itself is unchanged.
- `preferNoSystemAlertInterruptions = true` (iOS 14.5+) sets
  `setPrefersNoInterruptionsFromSystemAlerts` from `start` to `stop`, and not during a pause; the value found before is
  put back on every way out, and set again after a reset of the media services when the recording takes the session
  again. It works where the user's "Incoming Calls" setting is "Banner": the ringtone is silent and the recording goes
  on unless the call is answered. With "Full Screen" a call interrupts as usual. With `managesAudioSession = false`
  `prepare` refuses it with `UnsupportedCaptureOption(NO_SYSTEM_ALERT_INTERRUPTIONS, COMBINATION_NOT_OFFERED)`.
- Echo cancellation and noise suppression come only together, gain control only with both; anything else is
  `COMBINATION_NOT_OFFERED`. Voice isolation cannot be switched on by an app: the user does it in the system picker
  (`showSystemMicrophoneModePicker`), and `AppliedProcessing.systemMicrophoneMode` reads it back.
- `InputSelection.ConnectedHeadset` sets the session with the hands-free option from the start when its list has
  `BLUETOOTH`, so that a headset connected later is offered. A headset with a microphone is therefore in the
  hands-free (call quality) profile from the start of the recording even while a cable records; a Bluetooth speaker or
  headphones without a microphone keep their A2DP output. The preferred input follows the route changes. `WIRED` is the
  `headsetMic` port and `USB` the `usbAudio` port: a USB-C or Lightning headset is what iOS reports, so list both kinds
  to take any cable. Refused (`COMBINATION_NOT_OFFERED`) with `managesAudioSession = false`.
- Bluetooth: `BluetoothHeadset` enables the hands-free profile (full-band recording where iOS 26 and the headset support
  it and `preferHighQuality`), also for an LE Audio headset; every other selection keeps a headset's A2DP output.
- Playback (`RecordingRequest.playback`, or without one the same as `PlaybackPolicy()`: loudspeaker, other apps
  paused, except where a broadcast is captured): a connected headset carries
  it; with none it comes out of the loudspeaker, or the earpiece on request. With voice processing the system may
  narrow the routes to those fit for a call; read `PreparedRecording.output` and `OutputChanged`. In `measurement` mode the loudspeaker is noticeably quieter than in `voiceChat`. Other apps
  are stopped, paused, ducked or mixed as asked. With `otherAppsRequired = false` a session the system refuses to set up without mixing (as from the
  background) is taken mixing instead. `STOP` deactivates the session at the end without
  telling them that they may go on; `PAUSE` and `DUCK` tell them. With `managesAudioSession = false` the session, and so all of this, is yours.
- Channels: every recording asks the session for its channel count. Afterwards the app's earlier preference is put
  back; where it had none, which the system does not take back, the preference stays at the maximum the route had then,
  and the app's own capture code sees it.
- Voice processing routes and sounds like a call: the system switches the session to voice chat and allows Bluetooth
  hands-free itself. So that a headset's microphone is not taken unasked, `SystemDefault` then records from a wired or
  USB microphone present at the start, else from the built-in one. From iOS 17 other audio, the app's own file and
  video players included, is lowered only slightly unless `OtherAppsAudio.DUCK` is asked; before iOS 17 the system
  decides alone and can make it very quiet.
- Stereo: a 2-channel request on the built-in microphone asks for the stereo polar pattern (portrait orientation)
  where the hardware has it; `deviceChannelCount` says what was given. Not with voice processing, which is mono.
- Monitoring asks for a 5 ms IO cycle. Bluetooth output counts as headphones but adds 150 to 300 ms of delay.
- The system microphone mode applies to voice-processing audio only: `voiceIsolation` is read back `OFF` without it,
  and the mode picker offers the mode only during a voice-processing recording.
- A refused start says why where iOS does: `StartRefused(BACKGROUND_RESTRICTED)` for a recording started from the
  background, `StartRefused(BUSY)` during a call or while Siri records.
- A lost headset: from iOS 17 the system may post an interruption with the reason `RouteDisconnected` besides the route
  change. The library does not treat it as an interruption: it takes the session back, restarts the input on what is
  left and applies `inputLost`. With `managesAudioSession = false` it is an interruption and follows `audioTaken`.
  Where the system refuses the session twice, a recording that captures is told the interruption and that it is over
  without the advice to resume, so `CONTINUE` ends it.
- A loss during a releasing pause: the port list says nothing while the session is not held, so it is looked at on
  `resume()`. `STOP` then ends the recording; otherwise it goes on from the input there is, also in place of a chosen
  `Device`.
- An `InputStart` waits for a Bluetooth port; without one nothing waits, also for `BluetoothHeadset`.
- A phone call, Siri, an alarm and another app are one kind of interruption to iOS, so `phoneCall` never applies.
- A closed iPad cover mutes the built-in microphone: `InterruptionReason.BuiltInMicrophoneMuted` (iOS 14.5+).
- Device audio: only `DeviceAudioScope.ThisApp` (what the suite itself plays: live player, monitor, file and video
  players; not streamed HLS items, and clocks are not aligned) and a broadcast extension. No app can capture other apps
  otherwise. A broadcast needs no permission of your app; the user starts it. Time in which a broadcast delivered nothing
  is reported as lost audio. The extension can also write WAV and FLAC files of its own (`BroadcastOutputs`).
- Silencing is not reported (`silenceReporting` is `PLATFORM_CANNOT`); interruptions are.
- Files are created with the `CompleteUnlessOpen` protection class, so they can be written while the device is locked.
- **Opus** is encoded by the system (`AVAudioConverter`) into Ogg, at 8, 12, 16, 24 or 48 kHz, mono or stereo; other
  formats are answered as unsupported. `bitRate` becomes the nearest rate the encoder offers. The system encoder has
  no setting for `application` or `complexity`, so both are not used.
- A graph operation the system rejects raises an Objective-C exception; the library catches it and reports an engine
  failure. A second recording of the app's own audio is refused (`UnsupportedSource`) while one runs.

## Desktop (JVM)

Capture goes through Java Sound (`javax.sound.sampled`), part of JDK 21, on macOS, Windows and Linux. The microphone
signal is the system default: `ActualInput.signal` is `STANDARD`, `InputSignal.STANDARD` is accepted, and `RAW` and
`SPEECH` are refused with
`UnsupportedCaptureOption(INPUT_SIGNAL, PLATFORM_CANNOT)`.
With JDK 22+, `DesktopAudioBackend.AUTO` and `NATIVE` use a native host instead: CoreAudio on macOS, WASAPI on Windows,
and PulseAudio on Linux with a running PulseAudio or PipeWire server (see "macOS native", "Windows native" and "Linux
native" below; a run on JDK 22+ needs `--enable-native-access=ALL-UNNAMED` to stay free of warnings).
Elsewhere `AUTO` and `JAVA_SOUND` behave the same and `NATIVE` answers everything as unsupported
(`UNSUPPORTED_RUNTIME`). The two lists below describe Java Sound.

What works: the live stream, levels, custom processors, pause and resume, the device list, the choice of the system
default or a named device (`InputSelection.Device`), monitoring with `requireHeadphones = false`.

**`InputSelection.ConnectedHeadset`** needs a native host: Java Sound tells no device kinds, so there the support query
says `UNSUPPORTED_RUNTIME` and `prepare` fails with `InputUnavailable`. On the native hosts the device list is followed and
the stream is reopened on the headset that wins, at the same rate (a device that cannot deliver it is left alone); the
few missing milliseconds are reported as far as the capture times tell. `WIRED` and `USB` are what the host reports: a
USB headset is `USB`, and some systems report the headset jack as built-in. Playback stays with the default output of
the system. macOS means this desktop host.

**Playback (`RecordingRequest.playback`).** A desktop recording leaves playback alone: it goes to the default output,
mixed with what other applications play. So `PlaybackPolicy(BuiltInOutput.LOUDSPEAKER, OtherAppsAudio.MIX)` is
supported and every other policy is refused (`UnsupportedPlayback(PLATFORM_CANNOT)`), except that a best-effort
wish about other apps (`otherAppsRequired = false`) is left out instead; without a policy nothing is
asked. `PreparedRecording.output` and `OutputChanged` follow the default output on the native hosts; Java Sound does
not tell what kind of device it is (`null`).

**System suspend (every desktop host).** A computer that sleeps or hibernates while the input is open is noticed when
the input delivers again, and reported as `InterruptionReason.AudioSessionInterrupted(wasSuspended = true)`, subject
to `RecordingRequest.interruption` like any interruption:

- `STOP`, the default: the recording ends; the files hold the audio up to the sleep.
- `CONTINUE`: it goes on, and the time asleep is silence in the files and the stream, reported as
  `AudioLost(cause = INTERRUPTION)`. A long sleep is a long stretch of silence in the files.

The measure is the wall clock: a microphone that delivered nothing for more than 5 seconds of it counts as suspended,
so a process frozen that long (a debugger) or a clock set more than 5 seconds forward during a recording reads the
same way. A recording of device audio alone is told only on macOS and Linux (on Windows its silence fills the time).
Nothing is told while the recording is paused, and a stream the system ends on waking is `EngineDied` or a changed
input instead.

What does not:

- AAC files: `UnsupportedCodec`. WAV and FLAC files are written, and Opus with `kmptoolkit-audio-recorder-opus` (see
  "Formats").
- Reporting an overrun: Java Sound counts only the frames it hands over (`longFramePosition` included), so audio it
  drops when the recording is read too slowly is missing without a trace, and every later position is earlier by that
  much. The native hosts report it.
- Noise suppression, echo cancellation, gain control and voice isolation: `UnsupportedProcessing`. What the operating
  system itself does to the signal is not visible to Java, so the read-back says `Applied.UNKNOWN`.
- Device audio: `UnsupportedSource`.
- A choice of input by kind (built-in, wired, Bluetooth, or `ConnectedHeadset`): `InputUnavailable`. Java Sound tells no device kinds, and
  monitoring that requires headphones is refused for the same reason.
- A sample rate the device does not take under `RateConversion.PLATFORM_ONLY`: `UnsupportedFormat`. With
  `ALLOW_LIBRARY_RESAMPLER` the recorder opens 48 or 44.1 kHz and converts. A channel count it does not take is always
  converted by the recorder.
- Monitoring with `requireHeadphones` on the native hosts works when the default output is a wired headphone jack; a
  built-in speaker is `HARDWARE_ABSENT`, and a USB, Bluetooth or unknown output, which may be a speaker, is
  `PLATFORM_CANNOT`. Java Sound tells nothing about outputs, so there it is `UNSUPPORTED_RUNTIME`.

Behavior to know about:

- On macOS, Java Sound asks for the microphone like the native host. An application packaged by `jpackage` whose
  `Info.plist` has no `NSMicrophoneUsageDescription` is not opened: `PermissionDenied`. Another packaging is not
  recognised, and macOS is expected to end it.
- The native hosts run Java code on the audio threads of the system, so a garbage collection longer than one device
  buffer (about 10 ms) is an audible dropout in playback and, in capture, a reported gap. A low-pause collector (ZGC)
  helps two-way audio.
- **Permission is never reported.** On macOS the permission prompt belongs to the launching application, which needs
  `NSMicrophoneUsageDescription` in its bundle and, when it runs under the hardened runtime (a notarized application),
  the `com.apple.security.device.audio-input` entitlement. A denied application reads exact zeros; Windows with "Let
  desktop apps access your microphone" switched off is expected to do the same. When the first two seconds are exact
  zeros the recorder reports `InputSilenced(true)`, and takes it back when sound arrives. It is a heuristic for all of
  these: a muted or idle virtual input looks the same, so it is only reported and never ends a recording, whatever the
  interruption rules.
- Java Sound reports no device changes. A lost device is noticed when a chosen (`InputSelection.Device`) one leaves the
  device list, or when the line keeps returning nothing for about two seconds or does not return for four. Unless `inputLost` is `STOP` the system default is opened instead; under `STOP` the recording
  ends. A change of the system default is not followed on macOS and Windows. On Linux the recording may switch
  microphones without notice: the `default` ALSA device is a stream of the sound server, which moves it when the user
  picks another input, and `ActualInput` still names the old one.
- A capture line holds a second of audio, so a garbage collection or a busy machine does not lose sound. It is read in
  blocks of 20 ms, so this adds no latency.
- The widest format of the line is taken: float, else 32-, 24- or 16-bit integer (`ActualFormat.capturePrecision`).
  On Linux the `default` device converts, so a wider format there does not say what the hardware has.
- On Linux the named devices of the list are raw ALSA hardware (`plughw`). Choosing one opens the card past PipeWire or
  PulseAudio and locks it: other applications cannot use that microphone while it records, and a microphone in use is
  `StartRefused(BUSY)` or `EngineFailure`. Bluetooth microphones and echo-cancel or noise-filter sources are not in the
  list. `InputSelection.SystemDefault` goes through the server.
- A line that cannot be had is `StartRefused(BUSY)` only when the system says it is busy; a sandbox or a missing
  `/dev/snd` permission is an `EngineFailure` with the cause, or `InputUnavailable` where no device is visible at all.
- The device list is read every two seconds while somebody collects it.
- Without an explicit `RecordingStorage` path the recorder uses the user's data directory
  (`~/Library/Application Support`, `%LOCALAPPDATA%`, `$XDG_DATA_HOME` or `~/.local/share`) and, under it, the name of the
  `jpackage` launcher, or else of the main class or jar the JVM was started with.
- On Windows a recording file that is being written cannot be deleted, moved or replaced, by the app or by another
  program that does not share delete access. A second recorder that prepares into a path the first one holds fails with
  `RecorderError.OutputOpenFailed` and succeeds after the first one releases. On macOS and Linux the second one takes
  the path over.

### macOS native (JDK 22+)

- The system converts the microphone, and device audio, to the requested rate (`AudioConverter`);
  `ActualFormat.deviceSampleRate` is the device's own (usually 48 kHz). A conversion the system cannot make is
  `UnsupportedFormat` under `RateConversion.PLATFORM_ONLY`; with `ALLOW_LIBRARY_RESAMPLER` the recorder then opens 48 or
  44.1 kHz and converts (`ActualFormat.resampledFrom`).
- Noise suppression and echo cancellation come only together, and gain control only with both: a request for one of the
  three alone, or for gain control with just one of the others, is `UnsupportedProcessing`. Voice isolation is
  unsupported.
- Echo cancellation removes only what the voice unit plays itself. While a voice recording runs, the first
  voice-communication playback of the process on the default output goes through it; other playbacks, and one on a named
  device that is not the default output, are not cancelled. Switching the playback over leaves a short gap in it.
- Other applications are turned down as little as the system allows while the voice unit runs.
- Device audio of `ThisApp` or of a `Process` needs that process to be playing when the recording is prepared; macOS
  knows no audio object for a silent one, and the source is `InputUnavailable`.
- A choice of input by kind works. Device audio needs macOS 14.2. The system delivers stereo; a mono request is
  averaged by the recorder.
- One process is captured without its children only: `DeviceAudioScope.Process` needs `includeChildren = false`, the
  default `true` is `UnsupportedSource`. Windows is the other way round, so portable code chooses by the answer of
  `AudioInputs.support`. What the whole-system scope contains differs too: see each platform's notes.
- The system scope leaves this app's own sound out.
- AAC is written by the system encoder at its standard rates, one or two channels.
- A denied audio-capture permission is expected to yield silence, not an error.
- The permission is reported, and `prepare()` asks for it while it is undecided. **macOS ends a process that asks
  without the usage description.** A packaged `.app` without `NSMicrophoneUsageDescription` is therefore never asked:
  `prepare()` fails with `PermissionDenied`, and so does device audio without `NSAudioCaptureUsageDescription`. A JVM
  that is not packaged is asked, because the responsible application, a terminal or an IDE, cannot be read.
- The keys belong to the application that asks. A packaged app is that application: with Compose Desktop they go
  into `nativeDistributions { macOS { infoPlist { extraKeysRawXml = "..." } } }`, with `jpackage` into the
  `Info.plist` given by `--resource-dir`. Under `java` or `./gradlew run` the terminal or IDE owns the permission and
  the prompt names it. In the App Sandbox the microphone also needs `com.apple.security.device.microphone`.
- The microphone is opened with all its input channels, up to eight, and a request for fewer averages them
  (`ActualFormat.deviceChannelCount` tells the count of the device). A microphone on any input of an interface is
  heard, at a level divided by the number of inputs.
- A recording stays in the format it began with when the input changes under it: a new default device, another
  sample rate set in Audio MIDI Setup or another channel count is converted to it (more channels are averaged into
  those of the recording, fewer are repeated), and `InputChanged` reports a new device. A device chosen by id that leaves and is back within a second keeps serving; one that stays away is lost.
  The id of a USB device without a serial number names its port, so in another port it is another device.
- Device audio runs over the default output and follows it to another one. It is lost, like a microphone, when the
  system stops delivering it (`coreaudiod` restarting, for one).
- The private aggregate devices behind device audio and voice processing are not listed.

### Windows native (JDK 22+)

- The system converts the microphone to the requested rate; `ActualFormat.deviceSampleRate` is the device's mix
  rate (usually 48 kHz). A processed capture is the exception, see below.
- A recording without processing asks for the raw signal, past the driver's and Windows' effects (beam forming, noise
  suppression, "voice focus"), and reports them off. A device without raw support keeps them and the report says
  `Unknown`; only the user can turn them off then. A raw signal can be much quieter than the processed one.
- A recording on the default device follows it to another one, keeping the rate and channels it started with.
- When Windows invalidates a device that is still there (its "Default Format" or enhancements were changed, its driver
  or the audio service restarted, the PC woke up), the same device is opened again for about 5 s, a named one too, also while it is briefly not active: the
  recording reports a restart with the missing time, not a lost device or another input.
- A processed (voice) capture, and a `VoiceCommunication` player, use the devices you chose for calls ("Default
  Communications Device"), as calling applications do; the recording reports the input it took.
- A processed (voice) capture holds the microphone only while it records, and its audio carries no capture time.
- Noise suppression, echo cancellation and gain control come from the Voice Capture DSP, which gives mono at 8000,
  11025, 16000 or 22050 Hz only. A stereo request is filled from that mono. Another rate is captured at 16 kHz:
  `UnsupportedFormat` under `RateConversion.PLATFORM_ONLY`, converted with `ALLOW_LIBRARY_RESAMPLER`. Voice isolation is
  unsupported.
- A choice of input by kind works. A device that is part of the machine counts as built in (or wired, on a jack that
  says it is a headset), whatever bus its driver uses; a microphone plugged into a combined jack counts as built in.
- Device audio is converted to the requested rate the same way. One process is documented from build 20348 and is tried
  from Windows 10 2004 (19041; answered `Unknown` in advance); it is captured with its children only
  (`includeChildren = false` is unsupported). The system scope includes this app's own sound.
- While a captured process plays nothing, its track is silence of the same length (nothing is cut out of the time).
- AAC is written by Media Foundation at 44.1 or 48 kHz, one or two channels. A Windows without the media features
  (N editions without the Media Feature Pack, Server without Desktop Experience) answers `PlatformCannot` in advance.
- The permission is read from the privacy switches; Windows shows no prompt.
- The library takes no wake lock. An idle PC may sleep in the middle of a long recording: whether an open stream keeps
  it awake depends on the driver. To keep recording, the application holds
  `PowerSetRequest(PowerRequestSystemRequired)` itself (on macOS an `IOPMAssertion`); with Modern Standby a closed lid
  throttles desktop applications whatever they hold.
- Windows treats any stream on the default communications device (often the only microphone or headset) as a call and,
  by default, turns other applications down by 80 % while it is open: a recording, a level meter or a tuner included.
  The library asks Windows, on every stream that is not a conversation, to leave ducking out
  (`SetDuckingPreference`). The user can also
  turn it off in Sound settings, "Communications". The request is made on the application's audio session on that
  device, so its other sound there is not turned down for calls either.

### Linux native (JDK 22+, PulseAudio or PipeWire)

- Needs `libpulse.so.0` and a sound server (PipeWire serves through `pipewire-pulse`; a PulseAudio that starts on
  demand is started). Without them the recorder uses Java Sound; one created ten seconds or more later looks for the
  server again.
- Any sample rate the server takes: it converts, and so it does one or two channels. A recording of more than two
  takes the channels of the input as they are, unmixed, and the recorder converts where the counts differ
  (`ActualFormat.deviceChannelCount`).
- A choice of input by kind works where the server tells the bus of a device (USB, Bluetooth, built-in). Wired
  headphones and headsets on a built-in card are told by the connector in use (`analog-output-headphones`,
  `[In] Headset`); plugging or pulling one is reported on a running stream within about a fifth of a second, which ends
  a monitoring that requires headphones. A headphone port whose jack is empty is not wired, and an output that cannot
  say whether anything is plugged in is of unknown kind, so such a monitoring is refused on it.
- Device audio is the whole system only (the monitor of the default output); one application cannot be captured.
  It follows a new default output within about three seconds, also when the old one was unplugged, and what was not
  captured meanwhile is reported as lost. It ends when no other output appears within four seconds.
- A restarted sound server ends the streams as `EngineDied`, not as a lost device.
- A Bluetooth headset has a microphone only in its headset profile (HSP/HFP). In the music profile (A2DP)
  `InputSelection.BluetoothHeadset` is `InputUnavailable` unless the system switches profiles by itself; the library
  does not switch them.
- The server shows the app, and remembers its volume and device, by the `applicationName` of the factory (the program
  name by default). When it connects the default choice to another device it remembered, `ActualInput` names that one.
- No voice processing: noise suppression, echo cancellation and gain control are unsupported. A system echo-cancel
  module, if the user loaded one, appears as an input device like any other (with the native host only).
- The permission is not reported; there is no AAC encoder.

## When the system ends a recording

What can be told apart, and which rule applies:

| Cause | Android 10+ | Android 7 to 9 | iOS | Desktop |
|---|---|---|---|---|
| Phone call | `phoneCall` | `phoneCall` | `audioTaken` | not told |
| Assistant, another app | `audioTaken` | not told: silence, or the start is refused | `audioTaken` | not told |
| App suspended, computer asleep | - | - | `audioTaken` | `audioTaken` |
| Built-in microphone muted | - | - | `audioTaken` (iOS 14.5+) | - |
| Recording device gone | `inputLost` | `inputLost` | `inputLost` | `inputLost` |

On desktop the wait of an `InputStart` is normally none: a device that opens is ready. A wanted device that refuses is
tried again whenever the device list changes, as long as it stays connected and the refusal may pass: a refused
permission or format fails at once. Without another input to move to, a `CONTINUE` rule ends the recording as
`EngineDied` and a `PAUSE` rule leaves it paused for `resume()` to open anew, on the system default where the chosen
device is still gone; before `start` there is nothing to pause, so it ends as `EngineDied` too.

See [the guide](03-guide.md#when-the-system-ends-a-recording). Android: silencing ends a recording after the input has
stayed silenced for `RecordingRequest.silencedGrace` (400 ms by default), and the same delay goes before a `PAUSE`. iOS: an app suspended while recording is told on return, so stop on backgrounding if you
have no background mode. Desktop: a stream of exact zeros is only reported (`InputSilenced`), it never ends a recording.
