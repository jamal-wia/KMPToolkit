# kmptoolkit-audio-recorder — API reference

Package `io.github.jamal_wia.kmptoolkit.audio.recorder`. Everything here is since 8.0.0 unless the KDoc says otherwise.

## Factories

| Platform | Recorder | Inputs |
|---|---|---|
| Android | `createAudioRecorder(context, coroutineContext = Dispatchers.Default)` | `createAudioInputs(context)` |
| iOS | `createAudioRecorder(managesAudioSession = true, coroutineContext = Dispatchers.Default)` | `createAudioInputs(managesAudioSession = true)` |
| Desktop JVM | `createAudioRecorder(backend = DesktopAudioBackend.AUTO, coroutineContext = Dispatchers.Default, applicationName = null, encoders = emptyList())` | `createAudioInputs(backend = DesktopAudioBackend.AUTO, encoders = emptyList())` |

A `Job` in `coroutineContext` is ignored. `applicationName` is what a Linux sound server shows the app as and remembers
its volume and device under; `null` is the program name (the `jpackage` launcher, else the jar or main class); set it for a packaged app, because a
main class such as `MainKt` is shared by many. `managesAudioSession = false`: the app owns the `AVAudioSession`; the library
never configures or activates it, its category must allow recording and only `InputSelection.SystemDefault` can be
chosen. `core.audio.DesktopAudioBackend` (of kmptoolkit-core): `AUTO` uses the native host where there is one (JDK 22+: macOS, Windows, and Linux
with a PulseAudio or PipeWire server) and Java Sound elsewhere; `JAVA_SOUND` forces it; `NATIVE` answers everything as
unsupported when there is no native host. `encoders` takes `DesktopEncoder` add-ons; only artifacts of this suite
implement it (today `OpusEncoding` of [`kmptoolkit-audio-recorder-opus`](../kmptoolkit-audio-recorder-opus/04-api-reference.md)).
For one codec the first add-on that supports it encodes. Give `createAudioInputs` the same list, so that its
support answers match the recorder's. Without it desktop answers `Codec.Opus` with
`UnsupportedCode.OPTIONAL_MODULE_MISSING`.

## `AudioRecorder`

`@SubclassOptInRequired(ToolkitInheritanceApi::class)`: members may be added in a minor release.

### Transition table

| From \ Operation | `prepare` | `start` | `pause` | `resume` | `stop` | `cancel` |
|---|---|---|---|---|---|---|
| Idle, Completed | yes | no | no | no | no | no |
| Preparing | no | no | no | no | no | no |
| Ready, Armed | yes | yes | no | no | no | yes |
| Recording, WaitingForSound | no | no | yes | no | yes | yes |
| Paused | no | no | no | yes | yes | yes |
| Interrupted | yes | no | no | no | returns the result | yes |
| Failed | yes | no | no | no | no | with a partial result |
| Released | no | no | no | no | no | no |

A resume of a recording paused while waiting for sound returns to `WaitingForSound`. `Paused` may be published twice,
the second time with the exact elapsed.

### Members

| Member | Contract |
|---|---|
| `state: StateFlow<RecorderState>` | the lifecycle, starting at `Idle` |
| `elapsed: StateFlow<Duration>` | recorded audio in frames: without pauses and pre-roll, with lost audio; keeps the final value |
| `level: StateFlow<Float>` | peak `0f..1f` of the last window while recording or waiting for sound, else `0f` |
| `levelReadings: Flow<LevelReading>` | every window of recorded audio with its position; hot, a collector more than 64 behind (plus the windows of the pre-roll) loses the oldest |
| `input: StateFlow<ActualInput?>` | the microphone in use |
| `processing: StateFlow<AppliedProcessing?>` | what is applied; `Applied.UNKNOWN` where the platform does not tell |
| `audio: Flow<AudioChunk>` | all recordings; hot, never completes; a buffer of `bufferedChunks` (plus the pre-roll) per collector; empty without `outputs.stream` |
| `events: Flow<RecordingEvent>` | hot; a collector 256 events behind loses the oldest and receives `EventsLost` |
| `suspend support(request): SupportReport` | what `prepare` would answer, with this recorder's own encoders and session ownership; opens nothing |
| `suspend prepare(request): RecorderResult<PreparedRecording>` | checks and opens everything; a failure leaves nothing open and no file |
| `start()`, `pause()`, `resume(): RecorderResult<Unit>` | a refused `resume` leaves the state `Paused` |
| `suspend stop(): RecorderResult<RecordingResult>` | finishes every output; undelivered chunks still arrive |
| `suspend cancel(): RecorderResult<Unit>` | closes the input and deletes every created file |
| `release()`, `close()` | idempotent, never throws; an active recording is stopped and kept, its last writes may finish just after |

Operations may be called from any thread, one at a time in the order you mean. Only `IllegalArgumentException` (request constructors) and
`CancellationException` are thrown.

## Processing

`ProcessingRequest(noiseSuppression, echoCancellation, gainControl, voiceIsolation)`, each a `Toggle`: `OFF` (default),
`ON` (required: a platform without it refuses with `UnsupportedProcessing`) or `IF_AVAILABLE` (applied where the platform
can, left off where it cannot; where features come only together the largest offered set of those asked is applied).
Presets: `Off`, `VoiceCommunication` (noise suppression, echo cancellation and gain control, `IF_AVAILABLE`) and
`VoiceCommunicationStrict` (the same, `ON`). `AudioRecorder.processing` and `PreparedRecording.processing` tell what is
applied. `AudioInputs.support` and `AudioRecorder.support` answer `No` for an `IF_AVAILABLE` feature that would be left off.

## `RecorderState`

`Idle`, `Preparing`, `Ready(id)`, `Armed(id)`, `Recording(id)`, `WaitingForSound(id)`, `Paused(id, elapsed)`,
`Completed(result)`, `Interrupted(result, reason)`, `Failed(error, partial)`, `Released`. Extensions: `isRecording`
(`Recording` only) and `isActive` (`Recording`, `WaitingForSound`, `Paused`).

## Results and errors

- `RecorderResult`: `Success(value)` or `Failure(error)`; `getOrNull()`, `errorOrNull()`, `isSuccess`.
- `PreparedRecording(id, format, input, processing, files: List<PlannedFile>, output: AudioOutputKind?, audio: Flow<AudioChunk>?)`;
  `audio` is this recording's stream, buffered from `prepare` and completed after its last chunk, `null` without `outputs.stream`.
  `PlannedFile(output, path, track)`.
- `RecordingResult(id, frames, duration, format, files, lostFrames, preRollFrames)`: `frames` and `duration` include the pre-roll;
  `preRollFrames` (and `preRoll`) tell where `start` was in every file.
- `AudioChunk(recordingId, track, samples, channelCount, sampleRate, startFrame, droppedFrames, captureTimeNanos)` with
  `frameCount` and `startTime`; `toPcm16LittleEndian()` and `toShortArray()` give the 16-bit values of the WAV.
  `captureTimeNanos` is on `System.nanoTime()` on Android and desktop and on the system uptime on iOS.
- `RecordedFile(output, path, part, track, startFrame, frames, complete, error)`: one file or one part.
- `RecorderError`: `PermissionDenied`, `IllegalState(state, operation)`, `AlreadyReleased(operation)`,
  `DirectoryNotWritable(path, cause)`, `InsufficientStorage(path, requiredBytes, availableBytes)` (`-1` unknown),
  `UnsupportedFormat(requested, reason)`, `EngineFailure(operation, cause)`, `MicrophoneBusy(owner)`,
  `UnsupportedProcessing(feature, reason)`, `UnsupportedSource(reason)`, `UnsupportedCodec(output, reason)`,
  `InputUnavailable(reason)`, `OutputOpenFailed(output, error)`, `UnsupportedPlayback(reason)`,
  `UnsupportedCaptureOption(option, reason)` (`CaptureOption`: `PRIVACY_SENSITIVE`, `INPUT_SIGNAL`, `NO_SYSTEM_ALERT_INTERRUPTIONS`),
  `StartRefused(reason)`.
- `RecorderOperation`: `PREPARE`, `START`, `PAUSE`, `RESUME`, `STOP`, `CANCEL`.
- `InterruptionReason`: `AudioSessionInterrupted(wasSuspended)`, `BuiltInMicrophoneMuted` (iOS), `MicrophoneSilenced`,
  `EngineDied(platformCode)`, `InputDeviceLost`, `ProjectionStopped`.
- `PlaybackPolicy(builtInOutput, otherApps, otherAppsRequired)`: the app's wish for playback while the recording holds
  the microphone. `BuiltInOutput` (in `kmptoolkit-core`, `core.audio`): `LOUDSPEAKER` (default), `EARPIECE`; used only
  when no headset is connected. `OtherAppsAudio`: `STOP`, `PAUSE`, `DUCK`, `MIX` (shared with
  `LivePlaybackConfig.otherApps`). `PlaybackPolicy()` and `PlaybackPolicy(builtInOutput)` pause other apps' audio as a
  best effort; naming `otherApps` makes it required unless `otherAppsRequired = false`. A best-effort wish never fails
  `prepare`: where it cannot be met, or the system refuses it, their audio goes on. `PreparedRecording.otherApps` reads
  back what was asked of the platform (`null` where the app manages the session). A request without a policy behaves as
  `PlaybackPolicy()`. A required wish is honoured or refused: `SupportReport.playback` says in advance, `prepare` fails
  with `UnsupportedPlayback` (cannot) or `StartRefused(SESSION_REFUSED)` (the system said no). iOS applies it unless
  `managesAudioSession = false`, and app-audio capture alone does not offer the earpiece; Android and desktop answer per
  request (see the platform notes).
- `AudioOutputKind` (in `kmptoolkit-core`, `core.audio`, shared with the live player): `LOUDSPEAKER`, `EARPIECE`, `WIRED`, `USB`, `BLUETOOTH`, `OTHER`, `UNKNOWN`: where playback goes,
  from `PreparedRecording.output` and `RecordingEvent.OutputChanged`. Null / never told where the platform does not
  report it (Java Sound; Android outside a call before API 33).
- `RecordingEvent` (all with `recordingId` and `position`): see [the guide](03-guide.md#watching-events).
  `LossCause`: `PLATFORM_OVERRUN`, `ENGINE_RESTART`, `INTERRUPTION`, `INGEST_OVERFLOW`, `SOURCE_STALLED`.
- `Unsupported` and `UnsupportedCode` live in `io.github.jamal_wia.kmptoolkit.core.audio`.
- `UnsupportedCode`: `PLATFORM_CANNOT`, `OS_VERSION_TOO_OLD` (with `minimumPlatformVersion`), `UNSUPPORTED_RUNTIME`,
  `HARDWARE_ABSENT`, `COMBINATION_NOT_OFFERED`, `NOT_PERMITTED_BY_SOURCE_APP`, `OPTIONAL_MODULE_MISSING`.

## Request defaults

| Parameter | Default |
|---|---|
| `sources` | the microphone, `SystemDefault` |
| `format` | 48000 Hz, mono, `FLOAT32`, `ALLOW_LIBRARY_RESAMPLER` (`PLATFORM_ONLY` is the strict opt-in), 100 ms chunks |
| `processing` | off |
| `interruption`, `deviceLoss`, `pause` | `STOP`, `FOLLOW_SYSTEM`, `RELEASE_INPUT` |
| `interruptions` | what `interruption` and `deviceLoss` mean; by default `InterruptionRules()`. A constructor of its own takes it, without those two |
| `preRoll`, `trigger`, `split`, `monitoring` | none, `Immediate`, none, none |
| `level` | 50 ms window, floor -50 dBFS, silence below -50 dBFS for 1 s |
| `storage` | app-private directory, prefix `recording` |
| `minimumFreeSpaceBytes` | 8 MiB (0 turns the checks off) |
| `privacySensitive` | `false`: the platform's choice. `true` keeps other apps from recording beside this one (Android 11+; iOS always does); `SupportReport.privacySensitive` answers |
| `playback` | null: the platform's own behaviour (iOS: headset or loudspeaker, other apps stopped) |
| `inputSignal` | `InputSignal.AUTO`: the library picks (Android: `UNPROCESSED` where declared, else `VOICE_RECOGNITION`, `VOICE_COMMUNICATION` with echo cancellation or noise suppression). `RAW`, `SPEECH` and `STANDARD` choose exactly and are refused, never replaced, where the platform cannot (`SupportReport.inputSignals` answers) |
| `preferNoSystemAlertInterruptions` | `false`. iOS 14.5+: while recording, ringtones and system alerts do not interrupt (banner call display only; the call still interrupts when answered). Ignored by Android and desktop; refused with an app-owned session. *Since 8.0.0.* |
| `silencedGrace` | 400 ms: how long the system must keep the input silenced before a rule of `STOP` ends or one of `PAUSE` pauses the recording (Android 10+; no effect elsewhere; `Duration.INFINITE`: a silencing never does either) |

`RecordingStorage(directoryPath, directoryName, fileNamePrefix)`: see its KDoc for the rules of the three.

## Audio values

**Chunk invariant**, per collector and track:
`next.startFrame == previous.startFrame + previous.frameCount + next.droppedFrames`. A chunk holds
round(`sampleRate` x `chunkDuration`) frames, except one closed early by a loss (the next chunk then carries
`droppedFrames`) and the last one, produced by `stop`.

**Channel count.** When a source does not deliver the requested number of channels the recorder converts, and
`ActualFormat.deviceChannelCount` names the source count where known: many to one is the average, one to many is a
copy; between two layouts of several channels the first ones are kept and missing ones repeat.

**Conversion rule.** Samples are quantised once, to `sampleFormat`, before any output: integers scale by 32768 or
8388608, round to nearest with ties away from zero and clamp; NaN becomes 0; float is clamped to `[-1, 1]`. So the
stream and a lossless file agree value for value.

**WAV header rule.** 44 bytes for 16-bit mono or stereo, otherwise `WAVE_FORMAT_EXTENSIBLE` (68 bytes), float with a
`fact` chunk (80 bytes). Sizes are exact after every write; a part rolls over at the 4 GiB limit.

## Types

Invalid literal arguments throw `IllegalArgumentException`.

| Type | Holds | Bounds |
|---|---|---|
| `RecordingRequest`, `RecordingId` | everything one recording needs | `preRoll` 0..60 s; `minimumFreeSpaceBytes` >= 0; id non-blank, <= 128 |
| `AudioSources`, `DeviceAudioScope`, `TrackLayout` | what is recorded | mix gains 0..4; `combined` takes one microphone and one device source |
| `CaptureFormat`, `ActualFormat`, `wav.PcmFormat` | requested and delivered format | capture 8000..192000 Hz, 1..8 channels, chunk 1 ms..1 s |
| `ProcessingRequest`, `AppliedProcessing` | processing asked for and applied | off by default |
| `InputSelection`, `AudioDeviceId`, `AudioDeviceInfo`, `ActualInput` | which microphone | |
| `InputSelection.ConnectedHeadset(priority, preferHighQuality, switching, callMode)`, `BluetoothCallMode` (`HOLD`, the default; `AVOID`: Android only; also on `BluetoothHeadset`), `HeadsetSwitching` (`TO_PREFERRED`, the default; `STAY_WITH_CURRENT`: no arrival takes over from a headset that records), `HeadsetKind` (`WIRED`, `USB`, `BLUETOOTH`) | whichever headset is connected, followed for the whole recording, else the built-in microphone; `DeviceLossPolicy` does not apply, `InterruptionRules.inputLost` does | `priority` not empty, no kind twice; default `[WIRED, USB, BLUETOOTH]`; 8.0.0 |
| `InterruptionRules(audioTaken, phoneCall, inputLost)`, `InterruptionAction` (`STOP`, `PAUSE`, `CONTINUE`) | what each kind of interruption does, see [the guide](03-guide.md#interruptions) | defaults `STOP`, the same as `audioTaken`, `CONTINUE`; 8.1.0 |
| `InputStart`: `Immediate`, `WaitOrFallBack(timeout)`, `WaitOrFail(timeout)`, given to `AudioSources.microphone(input, start)` and read as `microphoneStart` | whether `prepare` waits for the wanted input, see [the guide](03-guide.md#waiting-for-the-input) | timeout 100 ms..30 s, 4 s by default; 8.1.0 |
| `InputSignal`, `ActualSignal` | which signal of it: `InputSignal` (`AUTO`, `RAW`, `SPEECH`, `STANDARD`) in the request, `ActualInput.signal` (`RAW`, `SPEECH`, `COMMUNICATION`, `STANDARD`, `UNKNOWN`) tells what opened | 8.0.0 |
| `RecordingOutputs`, `StreamOutput`, `WavOutput`, `EncodedOutput`, `ProcessorOutput`, `Codec`, `AudioProcessor` | where the audio goes | at least one output, distinct `OutputId`s; AAC 16000..320000, Opus 6000..510000 and complexity 0..10, FLAC 0..8. Opus files are named `.opus`; `application` and `complexity` are hints a platform encoder may ignore: it then keeps its own defaults (Android has no application setting) |
| `SplitPolicy`, `StartTrigger`, `Monitoring`, `LevelSettings`, policy enums | how it behaves | a split limit of at least 1 s or 64 KiB; level window 1 ms..10 s |
| `PreparedRecording`, `PlannedFile`, `RecordingResult` | what was opened and produced | |
| `AudioChunk`, `LevelReading`, `RecordingEvent`, `LossCause`, `OutputError` | live audio and events | `AudioChunk` has identity equality |
| `AudioInputs`, `Support`, `Unsupported`, `SupportReport`, `ProcessingFeature`, `StartRefusal` | advance answers | |
| Android `AudioSources.deviceAudio(projection, usages)`, `CapturedUsage` | device audio through `MediaProjection` | `usages` not empty |
| iOS `AudioSources.broadcastExtension`, `BroadcastAudioChannel`, `BroadcastTrack`, `BroadcastOutputs` | broadcast-extension audio | names non-blank |

`engine.AudioInputEngine`, `EngineSink`, `EncoderPort`, `MonitorPort` and their types are `@ToolkitInternalApi`.

## WAV (package `...audio.recorder.wav`)

- `WavCodec`: `maxDataBytes`, `headerBytes` (44, 68 or 80), `header`, `encodePcm16`, `encodePcm24`,
  `decodePcm16ToFloat`, `quantize`. Integer conversion scales, rounds ties away from zero and clamps; NaN is 0.
- `openWavWriter(files, path, format, options)` returns `WavResult<WavWriter>`. `WavWriter.write`, `finish`,
  `abandon`: the header is exact after every write, the first failure sticks and `finish` keeps what was confirmed,
  `SizeLimitReached` leaves the writer usable, use after `finish`/`abandon` is `Closed`. Not thread-safe.

## `Codec.Opus` options the platform encoders cannot honour (8.0.0)

A system encoder records with its own defaults where it has no setting, and the recording is not refused:

| Option | iOS | Android | Desktop (`-opus`) |
|---|---|---|---|
| `application` | not used | not used | used |
| `complexity` | not used | passed to the encoder | used |

On desktop the Concentus encoder of `kmptoolkit-audio-recorder-opus` (1.0.0) can fail on loud, clipped input at
`complexity` above 0, the default 10 included. It then restarts at complexity 0 with about 7 ms replaced, which may be
heard as a click; no event reports it. To rule it out, record loud material with `complexity = 0`
(see [the add-on's guide](../kmptoolkit-audio-recorder-opus/03-guide.md#files-and-failures)).

On iOS `bitRate` becomes the nearest rate the encoder offers for the format.

## Files of a recording

Generated names are `<prefix>_<millis>_<token>_<outputId>[_t1]_p<NN>.<ext>` (`<ext>` is `wav`, `flac`, `m4a` or, for
Opus, `opus`). With an explicit path, part 1 of track 0 keeps it; track 1 of `TrackLayout.Separate` adds `_t1`, and
later parts add `_p<NN>`, before the extension. A duration limit is exact; a byte limit is exact for WAV and
applied between writes for encoded files. A file output that falls further behind than its backlog ends with
`OutputError.Backlog` after writing what was queued. On iOS files are created with `CompleteUnlessOpen`.

## Monitoring

Hearing yourself starts with `start()`, not with `prepare()`, stops while the recording is paused and returns on
`resume()`. `prepare()` refuses a `monitoring` the platform cannot do now with `RecorderError.UnsupportedSource`. When
the headphones or the output are lost, or the monitor cannot be started again, the recording goes on and
`RecordingEvent.MonitoringStopped` is told; the next `resume()` tries again.

## Mixed microphone and device audio

With `TrackLayout.Mixed` the two sources are added in the recorder, after conversion to the requested rate, so the
engines may deliver different rates. The sources are aligned once, by the capture time of their first blocks (by the
arrival time where an engine gives none): the later one is preceded by silence, the earlier one loses its head. What one
source lacks while the mix goes on is silence in the file and a `RecordingEvent.AudioLost` naming its `track`
(0 microphone, 1 device audio). `LossCause.SOURCE_STALLED` covers a source that delivers nothing for a while or started
late: it is told once per stall, when the source is back or at stop, with the position where the stall began. A source
that comes back is aligned again by its capture time, so none of the audio it delivers afterwards is dropped. The
monitor hears the microphone only.

Capture times of the two sources more than 2 s apart at their first blocks are taken to come from different clocks:
the mix is then lined up by arrival time, and separate tracks are not lined up.

## Separate tracks of combined sources

With `TrackLayout.Separate` both tracks are positions on one time line, taken from the capture time of their first
blocks (again after a pause): frame 0 is the same instant in both files, the track that started later is preceded by
silence and reported as `LossCause.SOURCE_STALLED`. An engine that gives no capture time cannot be lined up: its track
starts at its first frame.

## `BroadcastAudioForwarder` (iOS only)

```kotlin
public class BroadcastAudioForwarder(channel: BroadcastAudioChannel, outputs: BroadcastOutputs = BroadcastOutputs()) {
    public fun forward(sampleBuffer: CMSampleBufferRef, type: RPSampleBufferType)
    public fun broadcastFinished()
}
```

The broadcast upload extension's side of `BroadcastAudioChannel`. Create one in the extension's
`RPBroadcastSampleHandler`, pass every sample buffer to `forward` (only `audioApp` and `audioMic` are used) and call
`broadcastFinished` at the end. It writes a ring file per track into the App Group container. Calls come from one
thread at a time. While it forwards it writes a heartbeat into the ring every 500 ms, so a silent broadcast is not
taken for a dead one; `broadcastFinished` stops it. It never throws while forwarding: without the App Group, or for a format other than 16-bit or Float32
linear PCM with one or two channels, the audio is dropped. The app records from the channel with
`AudioSources.broadcastExtension`.

With `BroadcastOutputs(wav = true)` and/or `flac = true` the extension also writes files of its own, whether or not the
app runs. App audio and microphone each get their own, of 16-bit samples at the rate and channel count ReplayKit
delivers: `<App Group container>/<directoryName>/<channelName>-<app|mic>-<startMillis>_p<NN>.<wav|flac>`, where
`startMillis` is the epoch time the forwarder was created at and `NN` counts from 01, for WAV and FLAC files
separately, so equal numbers need not hold the same audio. A new part starts when the format changes and when a WAV
file is full (4 GiB). The files have the `CompleteUnlessOpen` protection class. A WAV header is
exact after every buffer and a FLAC file keeps every whole frame, so a killed extension leaves readable files. A file
that cannot be written (a full disk) is given up and the forwarding goes on; an app recording from the channel is told
once with `RecordingEvent.ExtensionFileFailed`, and an app that is not recording is not told. The app reads, moves and
deletes the files; the library never does. While the device is locked the app cannot open them (`CompleteUnlessOpen`
lets only the handle that is already open go on).