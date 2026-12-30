# kmptoolkit-audio-recorder — Guide

## The lifecycle

The authoritative table is in the KDoc of `AudioRecorder`, repeated in [the API reference](04-api-reference.md#transition-table).

```
Idle -prepare-> Preparing -> Ready | Armed (pre-roll or trigger) -start-> Recording | WaitingForSound
Recording <-pause/resume-> Paused        stop -> Completed        cancel -> Idle (files deleted)
system ends it -> Interrupted(result, reason)        failure -> Failed(error, partial)
release (from anywhere) -> Released
```

- `start` never resumes; from `Paused` call `resume`.
- `cancel` deletes every file the recording created. `release` keeps the files of an active recording and deletes those
  of one only prepared.
- An illegal call returns `RecorderError.IllegalState` and changes nothing.
- `Armed` and a trigger mean the microphone is on (and the privacy indicator with it) before anything is written.

## Recipes

### Speech recognition: live stream and the same audio in a file

```kotlin
val request = RecordingRequest(
    outputs = RecordingOutputs(stream = StreamOutput(), files = listOf(WavOutput(OutputId("wav")))),
    format = CaptureFormat(16_000, 1, SampleFormat.INT16),
)
```

```kotlin
val prepared = recorder.prepare(request).getOrNull() ?: return
val audio: Flow<AudioChunk> = prepared.audio ?: return   // null only without a StreamOutput
scope.launch {
    audio.collect { chunk -> recognizer.send(chunk.samples) }
    recognizer.finish()                                 // the flow completed: the last chunk is in
}
recorder.start().errorOrNull()?.let(::handle)
```

`PreparedRecording.audio` buffers from `prepare`, so nothing is lost before the first `collect`, and completes after the
last chunk once the recording ends (stop, cancel, release, interruption or failure). It is meant for one collector.
`AudioRecorder.audio` is the hot stream of all recordings: a collector gets only what is produced after it started, and
it never completes. A slow collector loses the oldest chunks of its own buffer (`bufferedChunks`, on top of the chunks
of the pre-roll) and the next chunk carries `droppedFrames`:
`next.startFrame == previous.startFrame + previous.frameCount + next.droppedFrames`. The WAV is unaffected by a slow
collector. With several collectors the sample array is shared: treat it as read-only. Where the hardware or a desktop host does not
open at 16 kHz the library resamples and says so in `ActualFormat.resampledFrom`; an app that must not have the library
convert passes `RateConversion.PLATFORM_ONLY` and gets `UnsupportedFormat` instead; the system may still convert, and
`ActualFormat.deviceSampleRate` (where the platform tells it) says what the hardware runs at, so an app that wants
unconverted audio requests that rate.

Other apps' audio (music, a podcast) is paused while recording, wherever the platform can. To keep it playing, and
heard by the microphone, add `playback = PlaybackPolicy(otherApps = OtherAppsAudio.MIX)` to the request.

### Two-way conversation

```kotlin
val recorderRequest = RecordingRequest(
    outputs = RecordingOutputs(stream = StreamOutput()),
    format = CaptureFormat(16_000),
    processing = ProcessingRequest.VoiceCommunication,
    // By default the reply comes out of the loudspeaker unless a headset is connected, and other apps' audio pauses.
)
val player: LiveAudioPlayer = createLiveAudioPlayer(
    context,                                        // Android only
    LivePlaybackConfig(LiveAudioFormat(16_000, 1), usage = LivePlaybackUsage.VOICE_COMMUNICATION),
)
player.start()
incoming.collect { samples -> player.writeAll(samples) }
```

`RecordingRequest.playback` is null by default, which means `PlaybackPolicy()`: on every platform a connected headset
carries the reply (Bluetooth keeping its music quality unless the recording takes its microphone or echo cancellation
narrows the routes), otherwise the loudspeaker; other apps' audio pauses where the platform can (desktop leaves it
alone). `PlaybackPolicy(BuiltInOutput.EARPIECE, OtherAppsAudio.STOP)` asks for something else; ask
`support(request).playback` first, since a platform that cannot do it refuses the request. With
`otherAppsRequired = false` the wish about other apps is a best effort: it is never refused, and
`PreparedRecording.otherApps` says what was asked of the platform. `PreparedRecording.output` and the `OutputChanged`
event tell where the sound really goes.
Once the recording has ended the player's own `LivePlaybackConfig.builtInOutput` applies (the loudspeaker by default),
so a reply played after `stop()` is heard the same way.

Not every platform gives all three processing features (see the platform notes). `VoiceCommunication` asks for each with
`Toggle.IF_AVAILABLE`: it is never refused for a missing one, and `recorder.processing.value` tells what is applied (on
iOS and macOS echo cancellation and noise suppression come together). `VoiceCommunicationStrict`, or `Toggle.ON`, is
refused with `UnsupportedProcessing` instead; `AudioInputs.support` tells in advance.
Neither the player nor, by default, the recorder resumes by itself after a phone call.

### Which signal of the microphone

On iOS `preferNoSystemAlertInterruptions = true` keeps an incoming call shown as a banner, and other system alerts,
from interrupting a recording; answering the call still does. It is off by default, and Android and desktop ignore it.

`inputSignal` chooses the signal the microphone is read from; `InputSignal.AUTO` (the default) lets the library pick.

| Ask | Meaning | Android | iOS and macOS | Desktop |
|---|---|---|---|---|
| `AUTO` | the library picks | `UNPROCESSED` where declared, else `VOICE_RECOGNITION`; `VOICE_COMMUNICATION` with echo cancellation or noise suppression | measurement mode, voice-chat mode with voice processing | the system default |
| `RAW` | no platform processing in the path | `UNPROCESSED` where the device declares it | measurement mode, while the library holds the session | refused |
| `SPEECH` | tuned for speech recognition, no noise suppression and gain control | `VOICE_RECOGNITION` | refused | refused |
| `STANDARD` | the plain default microphone, with the device maker's own tuning and level | `MIC` | session mode `default`, while the library holds the session | the default line |

`recorder.input.value?.signal` (`ActualInput.signal`) tells what opened: `RAW`, `SPEECH`, `COMMUNICATION`, `STANDARD`, or
`UNKNOWN` where the platform does not tell (an app-owned iOS session, device audio). The explicit choices never fall
back: a signal the platform cannot open fails `prepare` with `UnsupportedCaptureOption(INPUT_SIGNAL, reason)`, and echo
cancellation, noise suppression or gain control asked `ON` next to them with `UnsupportedProcessing(feature,
COMBINATION_NOT_OFFERED)` (asked `IF_AVAILABLE` they are left off). `AudioInputs.support(request).inputSignals` answers in
advance. Under `AUTO` the signal may be `SPEECH` where a device declares `UNPROCESSED` and cannot open it.
`SPEECH` is Android only; `RAW` is the explicit choice that works on Android (where the device declares `UNPROCESSED`)
and on iOS and macOS. Desktop offers `AUTO` and `STANDARD`, so an app that runs everywhere asks `AUTO` or checks
`inputSignals` first. `STANDARD` is what 7.0 recorded on Android (`MediaRecorder.AudioSource.MIC`).

```kotlin
val raw = RecordingRequest(outputs = outputs, inputSignal = InputSignal.RAW)
if (inputs.support(raw).inputSignals[InputSignal.RAW] == Support.Supported) recorder.prepare(raw)
```

**A speech signal from shared code.** An explicit signal is never swapped for another, so the fallback is the app's,
decided in common code with the support query and no platform branches: `SPEECH` where offered (Android), else `RAW`
where offered (iOS and macOS; it is the measurement mode, which Apple's own speech recognition sample uses), else
`AUTO`.

```kotlin
suspend fun speechSignal(inputs: AudioInputs, request: (InputSignal) -> RecordingRequest): InputSignal =
    listOf(InputSignal.SPEECH, InputSignal.RAW).firstOrNull { signal ->
        inputs.support(request(signal)).inputSignals[signal] == Support.Supported
    } ?: InputSignal.AUTO

val signal = speechSignal(inputs) { RecordingRequest(outputs = outputs, inputSignal = it) }
recorder.prepare(RecordingRequest(outputs = outputs, inputSignal = signal))
```

### Studio: 48 kHz stereo 24-bit and hearing yourself

```kotlin
val request = RecordingRequest(
    outputs = RecordingOutputs(files = listOf(WavOutput(durability = Durability.Synced))),
    format = CaptureFormat(48_000, 2, SampleFormat.INT24),
    monitoring = Monitoring(),                      // requireHeadphones = true
)
```

Monitoring starts with `start()`, stops while paused and returns on `resume()`. `prepare()` refuses monitoring the
platform cannot do now (`UnsupportedSource`); on desktop `requireHeadphones = true` works only with a native host and
a default output it reports as a wired headphone (see the platform notes). Losing the
headphones stops monitoring, the recording goes on and `RecordingEvent.MonitoringStopped` is told.

### Long recording

```kotlin
val request = RecordingRequest(
    outputs = RecordingOutputs(files = listOf(EncodedOutput(OutputId("flac"), Codec.Flac()))),
    split = SplitPolicy(maxDuration = 30.minutes),
    pause = PauseBehavior.KEEP_INPUT,                // only if a resume must not reopen the microphone
    trigger = StartTrigger.OnSound(thresholdDbfs = -35f),
    preRoll = 5.seconds,
    minimumFreeSpaceBytes = 100L * 1024 * 1024,
)
```

`RecordingEvent.PartCompleted` tells when a part is closed and can be uploaded. Free space is checked every 2 s while
recording (reserve: half the minimum, at least 2 MiB, never above the minimum); below it the file outputs end with
`OutputError.StorageLow` and the stream goes on. On Android run the foreground service; on iOS set the `audio`
background mode. M4A does not survive a process death: use WAV, FLAC or Opus for long recordings.

Other apps' audio (music, a podcast) is paused while recording, wherever the platform can. To keep it playing, and
heard by the microphone, add `playback = PlaybackPolicy(otherApps = OtherAppsAudio.MIX)` to the request.

### Tuner, meter, spectrum

```kotlin
val request = RecordingRequest(
    outputs = RecordingOutputs(processors = listOf(ProcessorOutput(OutputId("fft"), AudioProcessor { analyse(it) }))),
    format = CaptureFormat(chunkDuration = 20.milliseconds),
)
recorder.levelReadings.collect { reading -> meter.show(reading.normalized) }
```

A processor runs on the pipeline: do not block it. One that throws is ended with `OutputFailed`, the recording goes on.
`level` also moves while `WaitingForSound`; `levelReadings` carries recorded audio only.

### Device audio with the microphone

```kotlin
// Android: a MediaProjection the app obtained with the user's consent
val device = AudioSources.deviceAudio(projection)
// or, on iOS (ThisApp only) and desktop (macOS and Windows: System, ThisApp, Process(pid); Linux: System):
val device = AudioSources.deviceAudio(DeviceAudioScope.ThisApp)

val sources = AudioSources.combined(AudioSources.microphone(), device, TrackLayout.Separate) // or Mixed()
```

`Separate` writes one file per track (track 1 has `_t1` in the name) and chunks carry `track`; `Mixed` writes one mix.
On Android the common `DeviceAudioScope` sources are refused: only the projection overload works. Desktop processes:
Windows needs `includeChildren = true`, macOS needs `false`; choose by `AudioInputs.support`. Desktop device audio needs
a native host (JDK 22+).

### Broadcast extension (iOS)

1. Add an App Group to the app and to a Broadcast Upload Extension target. The extension links a small Kotlin framework
   of its own that exports the recorder, **not** your app's shared framework: an extension has a memory limit of about
   50 MB, which a framework that also carries your UI does not fit. The recipe is below.
2. The extension's `RPBroadcastSampleHandler` is Swift: it creates one `BroadcastAudioForwarder`, passes every sample
   buffer to `forward(sampleBuffer:type:)` and calls `broadcastFinished()` at the end. The handler is below.
3. In the app record `AudioSources.broadcastExtension(channel, BroadcastTrack.MIXED)`.
4. The user starts the broadcast with the system picker; your app cannot start it.

The app reads the broadcast only while it runs: in the foreground, or in the background when other audio of its own
keeps it alive. The `audio` background mode alone does not, since reading the broadcast plays and records nothing, and
once iOS suspends the app more than the ring holds is reported as lost. For a broadcast of another app let the
extension write the files itself.

The framework module exports the recorder, so Swift uses the forwarder without a wrapper:

```kotlin
// broadcast/build.gradle.kts
kotlin {
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "Broadcast"
            isStatic = true
            export("io.github.jamal-wia:kmptoolkit-audio-recorder:<version>")
        }
    }
    sourceSets {
        commonMain.dependencies {
            api("io.github.jamal-wia:kmptoolkit-audio-recorder:<version>") // export needs api
        }
    }
}
```

```swift
import Broadcast
import ReplayKit

class SampleHandler: RPBroadcastSampleHandler {
    private var forwarder: BroadcastAudioForwarder?

    override func broadcastStarted(withSetupInfo setupInfo: [String: NSObject]?) {
        forwarder = BroadcastAudioForwarder(appGroupIdentifier: "group.com.example", writeWav: false, writeFlac: false)
    }

    override func processSampleBuffer(_ sampleBuffer: CMSampleBuffer, with type: RPSampleBufferType) {
        forwarder?.forward(
            sampleBuffer: Unmanaged.passUnretained(sampleBuffer).toOpaque(),
            type: Int64(type.rawValue)
        )
    }

    override func broadcastFinished() {
        forwarder?.broadcastFinished()
        forwarder = nil
    }
}
```

A Kotlin module needs at least one source file to build a framework; an empty one will do. Kotlin/Native passes
`Duration` as an opaque number, so the three-argument constructor keeps the default channel name and ring; a different
`BroadcastAudioChannel` is built in Kotlin.

`BroadcastOutputs(wav = true)` and/or `flac = true` make the extension also write
files of its own into the App Group, whether or not the app runs; a file it cannot write is told to a recording app
as `RecordingEvent.ExtensionFileFailed`. See
[the API reference](04-api-reference.md#broadcastaudioforwarder-ios-only).

### Network streaming both ways

Send the chunks of `PreparedRecording.audio` (`toPcm16LittleEndian()` or `samples`, with `startFrame` and
`droppedFrames`) to your transport and feed received audio to a `LiveAudioPlayer`. `write` and `writePcm16` queue without
suspending and return how much was taken; `writeAll` and `writeAllPcm16` suspend until all of it is queued.

## Opus on desktop

Desktop has no system Opus encoder. Add `kmptoolkit-audio-recorder-opus` and pass it when the recorder is created;
the request is the one you use on Android and iOS:

```kotlin
val recorder: AudioRecorder = createAudioRecorder(encoders = listOf(OpusEncoding))   // jvmMain
```

Ask for 8, 12, 16, 24 or 48 kHz, mono or stereo. AAC stays unavailable on Linux: use Opus or FLAC there.

## Asking before recording

`createAudioInputs(...)` gives `devices` (kept current while collected) and `support(request)`, a `SupportReport` of
`Supported`, `No(reason)` or `Unknown` for every part of a request. `Unknown` means only trying tells. On iOS
`showSystemMicrophoneModePicker()` opens the system picker, the only way to switch voice isolation on. Release it.

## Handling errors

| `RecorderError` | What to do |
|---|---|
| `PermissionDenied` | run your permission flow, then `prepare` again |
| `IllegalState`, `AlreadyReleased` | a wiring bug, or the system is just ending the recording |
| `DirectoryNotWritable`, `InsufficientStorage` | choose another path or free space |
| `UnsupportedFormat` | change rate or channels, or drop `RateConversion.PLATFORM_ONLY` |
| `UnsupportedProcessing`, `UnsupportedSource`, `UnsupportedCodec` | read `reason.code`; drop the feature (or ask it `IF_AVAILABLE`) or pick another |
| `InputUnavailable` | the chosen device is not there; fall back to `SystemDefault` with the user's knowledge |
| `OutputOpenFailed` | the file or encoder of `output` could not be opened |
| `MicrophoneBusy` | another recording (`owner`) or another app (`owner == null`) holds it |
| `StartRefused` | `SESSION_REFUSED`, `BUSY`, `BACKGROUND_RESTRICTED` or `UNKNOWN`; try again from the foreground |
| `EngineFailure` | log `cause`, prepare again |

`OutputError` arrives in `RecordingEvent.OutputFailed` and in `RecordedFile.error`, and ends only that output:
`File`, `Encoder`, `Backlog` (the writer fell behind `backlog`), `StorageLow`, `Processor`. Check
`RecordedFile.complete` before using a file.

## When the system ends a recording

`state` becomes `Interrupted(result, reason)`; the files are finalized. Before `start` the result is empty.

| `InterruptionReason` | Cause |
|---|---|
| `AudioSessionInterrupted(wasSuspended)` | iOS: call, Siri, another app, or the app was suspended. Android 7 to 9: a phone call. Desktop: the computer slept |
| `BuiltInMicrophoneMuted` | iOS: the hardware muted the built-in microphone (a closed iPad cover) |
| `MicrophoneSilenced` | Android 10+: the system silenced the input (a call, another app, or background without a service) |
| `EngineDied(platformCode)` | the media service or stream failed |
| `InputDeviceLost` | the device that was recording is gone, under an `inputLost` rule of `STOP` or `PAUSE` |
| `ProjectionStopped` | the Android projection stopped or the broadcast ended |

## Interruptions

`InterruptionRules` says what each kind of interruption does:

| Rule | Applies to | Default |
|---|---|---|
| `audioTaken` | the system or another app took the microphone | `STOP` |
| `phoneCall` | a phone call, where the platform names it: Android, calls of the phone itself. On iOS and desktop a call follows `audioTaken` | same as `audioTaken` |
| `inputLost` | the device that was recording is gone | `CONTINUE` |

Each rule is one `InterruptionAction`:

- `STOP`: the recording ends as `Interrupted`; its files are kept.
- `PAUSE`: `RecordingEvent.Interrupted` says why and the state becomes `Paused`. It stays there until the app calls
  `resume()`; it never resumes by itself. Before `start` there is nothing to pause, so it acts as `CONTINUE`.
- `CONTINUE`: the recording goes on as soon as the system allows, from another input if the device is gone; the gap is
  reported as `AudioLost`. If the system says not to resume, or refuses, the recording ends.

A rule of `PAUSE` wins over whatever comes after it: once a rule has asked for a pause, no end of a call or of another
interruption ends or resumes the recording, only the app does. Where the app resumed before that end arrives, it is told
as `InterruptionEnded(resumed = true)`.

```kotlin
// A lesson: an assistant is waited out, a call or a lost headset pauses until the user taps "continue".
val request = RecordingRequest(
    outputs = RecordingOutputs(files = listOf(WavOutput())),
    sources = AudioSources.microphone(InputSelection.ConnectedHeadset()),
    interruptions = InterruptionRules(
        audioTaken = InterruptionAction.CONTINUE,
        phoneCall = InterruptionAction.PAUSE,
        inputLost = InterruptionAction.PAUSE,
    ),
)
```

Offer "continue" whenever the state is `Paused` rather than wait for `InterruptionEnded`: not every platform tells a
paused recording that the interruption is over. A `resume()` during a call may fail, or be paused again.

A request with `interruption` and `deviceLoss` instead of `interruptions` keeps its meaning: `CONTINUE` for both kinds of
taken input, `STOP` for a lost device. With those two, a followed headset is never subject to the loss policy, and with
`SystemDefault` only desktop can tell that a device was lost; with `interruptions`, `inputLost` applies to every
selection.

A failed engine and an ended projection or broadcast always end the recording.

## Watching events

`events` delivers, with frame positions: `InputStarted` (the microphone really delivers), `InputChanged`,
`InputSilenced`, `OutputChanged`, `AudioLost`, `Interrupted`, `InterruptionEnded`, `ProcessingChanged`, `SilenceChanged`,
`MonitoringStopped`, `TriggerFired`, `OutputFailed`, `PartCompleted`, `ExtensionFileFailed`, `EventsLost`. Collect before `prepare` to see
everything.

## Whichever headset is connected

For a user who never thinks about microphones (reading aloud, dictation, a voice message, a lesson):

```kotlin
val request = RecordingRequest(
    outputs = RecordingOutputs(files = listOf(WavOutput())),
    sources = AudioSources.microphone(InputSelection.ConnectedHeadset()),
)
```

A wired or USB headset records if there is one, else a Bluetooth headset, else the phone. Headsets may be put on and
taken off at any time, also during a pause; the recording goes on in the same files and stream with the same format,
and `input` / `InputChanged` say what records now. Audio lost at a switch is reported as `AudioLost`, as far as the
platform can tell.

The order is yours. The first connected kind of the list records, a kind that is not listed is never taken, and the
phone's microphone is always the last resort:

```kotlin
InputSelection.ConnectedHeadset(listOf(HeadsetKind.BLUETOOTH, HeadsetKind.WIRED, HeadsetKind.USB))  // earbuds first
InputSelection.ConnectedHeadset(switching = HeadsetSwitching.STAY_WITH_CURRENT)                  // no jumping between headsets
InputSelection.ConnectedHeadset(callMode = BluetoothCallMode.AVOID)                               // experimental: see notes
InputSelection.ConnectedHeadset(listOf(HeadsetKind.WIRED, HeadsetKind.USB))                          // never Bluetooth
```

A higher kind that arrives takes over, a lower one does not. An empty list, or a kind twice, is an
`IllegalArgumentException`.

A Bluetooth headset is brought up without holding the recording: it goes on from the current microphone until the link
is up, and if the link cannot be made it simply stays there. While a Bluetooth headset is the input, playback goes
through its call link, in **call quality**, and follows back when it leaves; a playback policy's built-in output
applies only while no headset is connected.

### Waiting for the input

By default `prepare` does not wait for a followed headset: a Bluetooth one takes some seconds to come up, and the first
words are recorded by the phone. `InputStart` changes that, for any selection:

```kotlin
AudioSources.microphone(InputSelection.ConnectedHeadset(), InputStart.WaitOrFallBack(5.seconds))  // wait, then record anyway
AudioSources.microphone(InputSelection.ConnectedHeadset(), InputStart.WaitOrFail())               // only with a headset
AudioSources.microphone(InputSelection.BluetoothHeadset(), InputStart.WaitOrFallBack())           // the phone if it must be
```

Only a connected input is waited for: with no headset there is no delay, and `SystemDefault` and `BuiltIn` are never
waited for. `release()` or cancelling `prepare` ends the
wait and leaves nothing open. `resume()` never waits.

| Selection | No start given | With `Immediate` or `WaitOrFallBack` | With `WaitOrFail` |
|---|---|---|---|
| `SystemDefault`, `BuiltIn`, `BuiltInWithBluetoothOutput` | nothing to wait for | the same | the same |
| `PreferWired` | the wired or USB microphone, else the system's | the same | fails without a wired or USB microphone |
| `Device` | fails when it is not connected | the system's choice instead | as with no start given; a Bluetooth one (iOS) or one that does not open yet (desktop) is waited for, then fails |
| `BluetoothHeadset` | Android: `WaitOrFail(4.seconds)`; iOS and desktop: no wait, fails only without a Bluetooth microphone | may begin on another microphone and moves to the headset | fails unless the headset is up in time |
| `ConnectedHeadset` | `Immediate` | `WaitOrFallBack` waits for the headset the list selects | also fails when no listed headset can record |

## Recording in the background

The recorder has to live as long as the recording must, which is longer than the screen that started it. A recorder
released in a ViewModel's `onCleared` ends the recording when the user navigates away.

**Android.** Keep the recorder in an application-scoped holder and run a foreground service of type `microphone` (and
`mediaProjection` for device audio) while it records. The library starts no service and shows no notification.

```kotlin
object Recording {                                   // or a singleton of your DI graph
    private var instance: AudioRecorder? = null
    fun recorder(context: Context): AudioRecorder =
        instance ?: createAudioRecorder(context.applicationContext).also { instance = it }
}

class RecordingService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Your channel and notification; a tap on it should lead back to the recording screen.
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification(),
            if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
        )
        return START_NOT_STICKY
    }
}
```

Start the service while the app is visible, then `prepare` and `start`; after `stop` or `cancel` call `stopService`. The
screen only observes `Recording.recorder(context).state`. On API 33+ ask for `POST_NOTIFICATIONS` if the notification
must be visible.

**iOS.** Add the `audio` background mode and own the recorder outside the screen (an app-level object): releasing it in
`deinit` or `onDisappear` of a view ends the recording.

**Desktop.** Nothing special.

Ask for the microphone permission before `prepare`; `kmptoolkit-permission` does it with `CommonPermission.Microphone`.

## Finding recordings after a crash

A generated file name does not carry the `RecordingId`. To match files to your sessions after the process is killed,
store `PreparedRecording.files` together with your session between `prepare` and `start`, or give each output its own
`path`. A WAV, FLAC or Opus file found there is readable up to its last write; M4A is not.

```kotlin
val prepared = recorder.prepare(request).getOrNull() ?: return
sessions.save(sessionId, prepared.files.map { it.path })
recorder.start()
```

## More recipes

- **Save the last 30 seconds.** `preRoll = 30.seconds` keeps them while the recorder is `Armed`; `start()` then `stop()`
  writes them, and the next `prepare` opens the input again.
- **Push-to-talk.** `pause()` and `resume()` with `PauseBehavior.KEEP_INPUT` answer at once and the privacy indicator stays
  on. With the default `RELEASE_INPUT` every press waits for the device to open again.
- **Choosing a microphone.** `AudioInputs.devices.value.filter { it.isInput }` lists them and
  `InputSelection.Device(id)` takes one. Before storing an `AudioDeviceId` see whether it lasts: on Android it does not
  (it is new after a reconnect or a restart; store the kind and name), on iOS it is the port's UID, on a native desktop
  host it is kept across restarts, and on Java Sound it is the device name, numbered when two share it.
- **Device audio from common code.** The device source is per platform, since Android needs a `MediaProjection`:
  declare `expect fun deviceAudioSource(): AudioSources?` and return `null` where you have none.

## Ownership and release

The object that lives as long as the recording must owns the recorder and releases it, once: an application-scoped
holder or a service, or, when the recording ends with its screen, a ViewModel's `onCleared`, a component's
`doOnDestroy`, a `deinit`. Release `AudioInputs` and players too. A cancelled `prepare` leaves nothing open.

## Common mistakes

- Collecting `AudioRecorder.audio` after `start()` and missing the first chunks: `PreparedRecording.audio` misses
  none.
- Treating `release()` as if the files were closed when it returns.
- Assuming a feature exists: ask `support` or handle the typed refusal.
- Expecting `requireHeadphones = true` to work on Java Sound, or with a USB or Bluetooth output on desktop.
- Recording in the background without the Android foreground service or the iOS background mode.
