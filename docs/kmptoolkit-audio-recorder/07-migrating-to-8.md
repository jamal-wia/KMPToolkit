# kmptoolkit-audio-recorder — Migrating from 7.x to 8.0.0

The recorder was rebuilt. Find call sites with
`rg -n 'createAudioRecorder|AudioRecorderConfig|AudioFormat\.|levelSamples|outputPath|RecordingLost|StorageLow' -g '*.kt' -g '*.swift'`.

| 7.x | 8.0.0 |
|---|---|
| `createAudioRecorder(context, AudioRecorderConfig(...))` then `prepare()` | `createAudioRecorder(context)` then `prepare(RecordingRequest(...))`; see below |
| `prepare(path)` | `EncodedOutput(..., path = path)` or `WavOutput(path = path)` |
| `AudioFormat.M4A` with `bitRate` | `EncodedOutput(OutputId("m4a"), Codec.Aac(128_000))`; the bit rate is per channel |
| `AudioFormat.WAV` (iOS only) | `WavOutput` (every platform) |
| `AudioFormat.AAC` (ADTS) | removed: use `Codec.Flac`, `Codec.Opus` (on desktop with `kmptoolkit-audio-recorder-opus`) or `WavOutput` to survive a crash, or `Codec.Aac` |
| `sampleRate` in the config | `CaptureFormat(sampleRate = ...)`; default 48000 |
| `AudioRecorderConfig.levelFloorDbfs` | `RecordingRequest.level` (`LevelSettings`) |
| `channelCount` | `CaptureFormat(channelCount = ...)` |
| `storage`, `minimumFreeSpaceBytes` | same names on `RecordingRequest`; the reserve rule is unchanged |
| `levelUpdateInterval` | `LevelSettings.window` |
| `durationUpdateInterval` | removed: `elapsed` moves as audio arrives, see `CaptureFormat.chunkDuration` |
| `AudioRecorderConfig.HIGH_QUALITY` | `CaptureFormat(48_000, 2)` with `Codec.Aac(128_000)`: the bit rate is now per channel, so 256 000 would mean 512 kbit/s |
| `AudioRecorderConfig.DEFAULT_*` | removed |
| `RecordedFile.duration` | `RecordingResult.duration` |
| `RecorderState.Completed.recording` | `Completed.result.files` |
| `RecorderState` with an output path, `state.outputPath` | states carry a `RecordingId`; paths are in `PreparedRecording.files` / `RecordingResult.files` |
| `Completed` / `Interrupted` with a `RecordedFile` | with a `RecordingResult` (several files) |
| `stop()` returning `RecordedFile` | returns `RecordingResult` |
| `levelSamples` | `levelReadings.map { it.normalized }` |
| `InterruptionReason.StorageLow` | `RecordingEvent.OutputFailed(error = OutputError.StorageLow)`; the recording goes on. With files only, `stop()` on that event |
| `RecorderError.RecordingLost` | `Interrupted` or `Failed` with `RecordedFile.complete == false` |
| `UnsupportedFormat(format)` | `UnsupportedFormat(requested: CaptureFormat, reason: Unsupported)` |
| `AudioSessionInterrupted` (object) | `AudioSessionInterrupted(wasSuspended)` |
| implementing `AudioRecorder` | opt in to `ToolkitInheritanceApi` |
| `FakeAudioRecorder(config)` | `FakeAudioRecorder()`; `failNextOperationWith` is `failNext`, `advanceElapsed` is `emitChunk`, `simulateRecordingLost`, `preparedPaths`, `completedRecordings` are gone |

```kotlin
// 7.x
val recorder = createAudioRecorder(context, AudioRecorderConfig(format = AudioFormat.M4A, sampleRate = 44_100))
recorder.prepare()

// 8.0.0
val recorder = createAudioRecorder(context)
recorder.prepare(
    RecordingRequest(
        outputs = RecordingOutputs(files = listOf(EncodedOutput(OutputId("m4a"), Codec.Aac(128_000)))),
        format = CaptureFormat(sampleRate = 44_100),
    ),
)
```

## Swift call sites

The iOS factory was `createAudioRecorder(config, coroutineContext)` and is now
`createAudioRecorder(managesAudioSession, coroutineContext)`. Swift sees no Kotlin default values, so pass both.

## Behaviour changes that compile unchanged

- Android: a recording without a `PlaybackPolicy` now pauses other apps' audio (a transient audio focus), as iOS
  now does (and did in 7.x). To keep it playing set `playback = PlaybackPolicy(otherApps = OtherAppsAudio.MIX)`.
- iOS: one recorder of the process holds the microphone (`MicrophoneBusy` for a second). Players no longer switch the session to `Playback`
  during a recording, and releasing the last holder restores the category found before.
- Android: M4A is now encoded from PCM with `MediaCodec`, with different encoder settings.
- Android: 7.0 recorded from `MediaRecorder.AudioSource.MIC`. The default `InputSignal.AUTO` records from
  `UNPROCESSED` or `VOICE_RECOGNITION` instead, which on most devices is quieter and tuned differently. For the sound
  of 7.0 set `inputSignal = InputSignal.STANDARD`.
- `release()` returns before the files of an active recording are closed.
- `elapsed` excludes the pre-roll.

## An app that fed its own `AudioRecord` stream

Request a stream and a `WavOutput` with `CaptureFormat(16_000, 1, SampleFormat.INT16)` (the
library resamples where the hardware does not open at that rate) and collect `audio`: silencing is `RecordingEvent.InputSilenced`, a slow reader
sees `droppedFrames` instead of a silent drop, the WAV holds the same values as the stream, and headset routing is
`InputSelection.PreferWired` or `BluetoothHeadset`.

## iOS: other apps' music after playback

In 7.0 an audio player activated the session and never deactivated it, so music it had stopped stayed stopped, and the
docs advised the app to deactivate the session itself. In 8.0 the library does it when the last holder lets go; remove
that call from the app. For the 7.0 behaviour pass `createAudioPlayer(resumeOtherApps = false)`. Details:
[audio player platform notes](../kmptoolkit-audio-player/05-platform-notes.md).

## iOS: the audio player claims the session at play

7.0 activated the session while loading and ignored a refusal; 8.0 activates it at `play()`. Other apps keep playing
until then, and a play refused during a phone call leaves the player `Paused` with the reason in `playRefusalFlow`.
