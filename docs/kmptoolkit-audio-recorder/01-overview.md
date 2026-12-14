# kmptoolkit-audio-recorder — Overview

The suite's owner of microphone work, on Android, iOS and desktop JVM (macOS, Windows, Linux). Since 8.0.0 it is built
around one PCM pipeline: the audio of one recording goes, value for value, to any combination of a live stream, files
(WAV, FLAC, AAC, Opus) and your own processor. Failures are typed values, never thrown platform exceptions.

```kotlin
val recorder: AudioRecorder = createAudioRecorder(context)   // Android; no argument on iOS and desktop

val request = RecordingRequest(
    outputs = RecordingOutputs(stream = StreamOutput(), files = listOf(WavOutput())),
    format = CaptureFormat(sampleRate = 16_000, sampleFormat = SampleFormat.INT16),
)
val prepared: PreparedRecording = when (val result = recorder.prepare(request)) {
    is RecorderResult.Success -> result.value
    is RecorderResult.Failure -> return handle(result.error)
}
// Buffered since prepare, completes after the last chunk of this recording.
scope.launch { prepared.audio?.collect { chunk -> send(chunk.samples) } }
recorder.start().errorOrNull()?.let(::handle)    // StartRefused, MicrophoneBusy: nothing is recording
```

## What it does

| Scenario | What you use |
|---|---|
| Speech recognition and dictation | `PreparedRecording.audio` (float chunks with positions and reported losses) and a `WavOutput` with the same values |
| Two-way conversation | `ProcessingRequest.VoiceCommunication` and a `LiveAudioPlayer` of `kmptoolkit-audio-player` |
| Music and studio | rate, 1 to 8 channels, 16/24-bit or float, no processing by default, `Monitoring` |
| Long recording | `SplitPolicy`, pre-roll, `StartTrigger.OnSound`, FLAC, free-space watch |
| Instruments and analysis | `levelReadings`, `AudioProcessor`, short `chunkDuration` |
| Network streaming | `audio` with a bounded buffer per collector; `LiveAudioPlayer` for the other direction |
| Device audio | what other apps or this app play, as far as each system allows, alone or with the microphone |

Common to all of them:

- **Every failure is a value.** `RecorderError`, `OutputError`, `InterruptionReason`. What a platform cannot do is
  answered as unsupported, can be asked in advance (`AudioInputs.support`) and is never silently replaced.
- **Doomed recordings fail in `prepare`**, before anything is written: permission, support, the microphone owner,
  directories and free space.
- **One microphone owner per process.** A second recording is refused with `MicrophoneBusy`; one recording may have
  many outputs.
- **Lost audio is reported** with its position and length, and the files keep it as silence, so positions stay valid.
  The one exception is desktop Java Sound (JDK 21, or `DesktopAudioBackend.JAVA_SOUND`): it cannot tell that the system
  dropped audio, so what it drops is missing from the recording without a report.
- **An output failing does not stop the others.** A full disk ends the file outputs and the stream goes on.
- **A recording the system ends is a value too:** `RecorderState.Interrupted` with a result and a reason.
- **Nothing about the platform audio state is left behind** after release (one Android exception, see
  [platform notes](05-platform-notes.md)).

## What this is **not**

- **Not a speech recognizer.** It delivers audio; recognition, models and chunking for them are yours.
- **Not a permission requester** and it declares no permission. The one exception is the desktop JVM on macOS, where
  `prepare()` asks the system while the permission is undecided, with the native host only (JDK 22+).
- **Not a background service starter.** No foreground service, notification or wake lock; see the platform notes.
- **Not a way to capture what a system does not allow.** No app can capture other apps on iOS outside a broadcast
  extension, voice calls are never capturable on Android, and Linux gives only the whole system, through the native
  host (JDK 22+).
- **Not a player.** Live playback is in `kmptoolkit-audio-player`.
- **Not a resumer by default.** `InterruptionPolicy.STOP` ends the recording on a system interruption; `CONTINUE` is
  opt-in.
- **Not a scheduler of your calls.** Any thread may call the operations and transitions are serialised, but their order
  is yours: do not race `start`, `stop` and `release` against each other. Collect the flows from anywhere.
- **Not self-releasing.** Call `release()`.

Much of the platform behaviour is **not observed on a device**: the tests drive fakes. See "Verified on a device" in the
[platform notes](05-platform-notes.md#verified-on-a-device) before you rely on it.

## Read next

- [`02-getting-started.md`](02-getting-started.md) — setup per platform and a first recording
- [`03-guide.md`](03-guide.md) — recipes per scenario, the lifecycle, errors
- [`04-api-reference.md`](04-api-reference.md) — every public symbol and its contract
- [`05-platform-notes.md`](05-platform-notes.md) — permissions, limits, what was observed
- [`06-testing.md`](06-testing.md) — test doubles
- [`07-migrating-to-8.md`](07-migrating-to-8.md) — from 7.x
