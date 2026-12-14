# kmptoolkit-audio-recorder — Platform notes

> **8.0.0 (unreleased).** The recorder API was replaced. What follows still describes 7.0.0 and will be rewritten
> before the release; until then the KDoc of `AudioRecorder`, `RecordingRequest` and `RecorderState` is the
> reference, and the changes are listed under `[Unreleased]` in `CHANGELOG.md`.

What the consuming app must declare, and where the two platforms genuinely differ behind the common
interface.

## Permissions and manifest entries — your responsibility, not this library's

### Android: `RECORD_AUDIO`

**This module does not declare `RECORD_AUDIO`, and it never will.** Declare it in your own app:

```xml
<uses-permission android:name="android.permission.RECORD_AUDIO" />
```

Consistent with [`../01-architecture.md`](../01-architecture.md#android-manifests): a permission in a
library manifest is merged into every consumer's app silently. `RECORD_AUDIO` is a runtime,
dangerous permission that shows up in the Play Store listing and in the app's permission screen —
adding it to an app that merely depends on this library, perhaps without recording anything, is not
a decision a library gets to make. The module has an `androidHostTest` case that asserts the
permission is absent from the merged manifest, so this cannot regress by accident.

`RECORD_AUDIO` is also a **runtime** permission (dangerous, since API 23). Declaring it is not
enough; you must request it and the user must grant it.

**This module never requests it either.** It only reports:

```kotlin
when (val result = recorder.prepare()) {
    is RecorderResult.Failure -> {
        if (result.error == RecorderError.PermissionDenied) {
            // run your own permission flow, then prepare again
        }
    }
    is RecorderResult.Success -> {
        // granted: the recorder is Ready
    }
}
```

`prepare()` checks `Context.checkSelfPermission(RECORD_AUDIO)` before it touches `MediaRecorder`, so
a missing grant is a `RecorderError.PermissionDenied` value rather than the `RuntimeException`
`MediaRecorder.start()` would throw. Requesting the permission needs an Activity, a rationale
dialog, and copy in the user's language — all of which belong to the app.

The check runs on every `prepare()`, so the recover path is simply: request, then prepare again.

### iOS: `NSMicrophoneUsageDescription`

```xml
<key>NSMicrophoneUsageDescription</key>
<string>Records your voice notes.</string>
```

**Unlike the Android case, this one is not recoverable.** If the key is missing, iOS terminates the
app the moment it touches the microphone — before any Kotlin code can turn it into a
`RecorderError`. There is no fallback a library can provide; the key must be there.

`prepare()` checks `AVAudioSession.recordPermission` and reports
`RecorderError.PermissionDenied` when the user has not granted access. It does **not** call
`requestRecordPermission` — that shows a system prompt, and when that prompt appears is a product
decision.

### Background recording

Neither platform records in the background without extra setup that this library does not do: a
foreground service with `foregroundServiceType="microphone"` on Android, the `audio` background mode
on iOS. Add that infrastructure in your app if you need it. What happens without it differs, and
the library reports it: see "When the system ends a recording" below.

## Format support

| `AudioFormat` | Android | iOS |
|---|---|---|
| `M4A` | `OutputFormat.MPEG_4` + `AudioEncoder.AAC` | `kAudioFormatMPEG4AAC` |
| `AAC` | `OutputFormat.AAC_ADTS` + `AudioEncoder.AAC` | `kAudioFormatMPEG4AAC` (container from the extension) |
| `WAV` | **unsupported** — `prepare` returns `UnsupportedFormat` | `kAudioFormatLinearPCM`, 16-bit, little-endian |

`MediaRecorder` has no linear-PCM output format. Rather than write AAC into a file named `.wav` —
which is what the code this module was ported from did — `prepare()` refuses. If you need WAV on
both platforms, record `M4A` and transcode, or use `AudioRecord` directly.

`bitRate` is ignored for `WAV`, which is uncompressed.

## Android

- **`MediaRecorder` instance per recording.** A fresh one is built in `prepare()` and destroyed in
  `release()`. Reusing one across recordings would mean driving `reset()` correctly from every state
  the platform machine can be in; a new allocation is cheaper than that class of bug.
- **`MediaRecorder(context)` on API 31+**, the deprecated no-arg constructor below it. The context
  variant lets the platform attribute the recording to the app for privacy indicators.
- **`pause()`/`resume()` exist unconditionally.** They landed in API 24, which is this library's
  `minSdk`. They still throw for output formats that do not support them, which surfaces as
  `EngineFailure(PAUSE, cause)` with the recording still running.
- **System events are reported.** `setOnErrorListener` and `setOnInfoListener` are installed once
  `prepare()` succeeds and removed before `stop()` and in `release()`; on Android 10+ an
  `AudioRecordingMonitor` callback reports a silenced input too. See "When the system ends a
  recording" below. The silencing monitor and the level reading are best effort: a framework that
  refuses them, or lacks one of their methods (a `LinkageError`), leaves a recorder that works without
  silence detection or with a level that does not move. This includes reading the configuration the
  platform's callback delivers: a refused read reports no change.
- **Free space** comes from `kmptoolkit-files` (`FileAccess.freeSpaceBytes`) on the output directory, asked only
  after the path is confirmed to be an existing directory; it respects per-user quotas. A path that is not an
  existing directory, or one the platform cannot answer for, is reported as unknown, and an unknown skips the
  check rather than failing the recording — a bare `0` for a missing path would be indistinguishable from a
  genuinely full volume.
- **Directory creation** goes through `kmptoolkit-files` (`createDirectories`), then checks that the path is a
  directory (links followed) and `canWrite()`. A `SecurityException` from a path outside the sandbox is exactly
  the "not writable" answer, so it is reported as `DirectoryNotWritable`, not thrown.
- **iOS directory and file checks.** A `directoryPath` that is a regular file, not a directory, is reported as
  `DirectoryNotWritable` too. A failed `prepareToRecord()` deletes nothing inside the engine: the recorder removes
  the file only when this attempt created it and still owns the path.
- **Scoped storage.** The default output is app-private (`Context.getFilesDir()`), which needs no
  storage permission. Pointing `RecordingStorage.directoryPath` at shared storage is your call, and
  brings that platform's permission rules with it.

## iOS

- **Opus** is encoded by the system (`AVAudioConverter`) into Ogg, at 8, 12, 16, 24 or 48 kHz, mono or stereo; other
  formats are answered as unsupported. `bitRate` becomes the nearest rate the encoder offers. The system encoder has
  no setting for `application` or `complexity`, so both are not used. Tested on the simulator only.
- **`AVAudioSession` is shared process state.** The recorder, `kmptoolkit-audio-player` and
  `kmptoolkit-video-player` hold it through one coordinator in the suite. `prepare()` takes an input
  hold: the category becomes `AVAudioSessionCategoryPlayAndRecord` (default mode) and the session is
  activated. A player that loads while the hold lives leaves the category alone, so it cannot take
  the input away from a recording. `release()` (and the release inside `stop()` / `cancel()`) gives
  the hold back, on every failure path too. When the last hold of the process is given back, the
  category, mode and options found before the first one are restored; if that last hold is the
  recorder's, the session is also deactivated with
  `AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation`, so a backgrounded music app resumes
  promptly. If a player is still loaded when the recording ends, the category becomes `Playback` and
  the session stays active. The category is not configurable; `PlayAndRecord` rather than `Record` so
  an app that plays the recording back does not have to fight the module over the session.
- **One recorder at a time holds the input.** While one recorder is prepared (from `prepare()` until
  its release, `stop()` or `cancel()`), `prepare()` of a second one fails with
  `EngineFailure(PREPARE, cause)`. The first is not disturbed.
- **`managesAudioSession = false`** (`createAudioRecorder(managesAudioSession = false)`): the app owns
  the session. The recorder never configures, activates or deactivates it, and `prepare()` fails with
  `EngineFailure(PREPARE)` naming the category unless it is `PlayAndRecord` or `Record`. Set the
  category and activate the session before preparing.
- **Interruptions are observed.** An `AVAudioRecorderDelegate` (held by a strong field — the
  recorder's own `delegate` property is weak) and observers for
  `AVAudioSessionInterruptionNotification` and `AVAudioSessionMediaServicesWereResetNotification`
  report what the platform does on its own. They are removed in `release()` and before `stop()`,
  so a recording you ended is never reported as one the system ended. See "When the system ends a
  recording" below.
- **Session activation errors are not swallowed.** The `NSError` of `setCategory` and `setActive` is
  captured; a session the system refuses to configure fails `prepare()` as
  `EngineFailure(PREPARE, cause)` with the platform's description, instead of failing later as a
  misleading `START` failure.
- **`release()` always stops the recorder.** An interrupted `AVAudioRecorder` reports
  `recording == false` while still holding its file open, so the recorder is stopped
  unconditionally rather than only when it claims to be recording.
- **`AVAudioRecorder` reports failure by returning `false`**, and Kotlin/Native cannot catch an
  Objective-C exception at all. Every `false` is converted into a Kotlin exception internally, which
  is why `EngineFailure.cause` is often a plain `IllegalStateException` with no platform detail: that
  is genuinely all the platform said.
- **The container comes from the file extension.** `M4A` and `AAC` both encode with
  `kAudioFormatMPEG4AAC`; the `.m4a` / `.aac` extension decides how it is wrapped. Passing an
  explicit `outputPath` with an unexpected extension can therefore produce a file whose container
  does not match your `AudioFormat` — keep the extension consistent with the format.
- **The default directory is `Documents`**, which is backed up by iCloud and visible in the Files app
  if the app opts in. Point `RecordingStorage.directoryPath` at `Library/Caches` for recordings you
  do not want backed up.
- **Free space** comes from `NSFileSystemFreeSize`, which reports the volume's free space and does
  not account for iOS's "purgeable" space — it can under-report what is actually available. A path
  the platform cannot answer for is reported as unknown, and an unknown never blocks a recording.
  The recorder reads it through `kmptoolkit-files` (`FileAccess.freeSpaceBytes`), which does the same
  `NSFileSystemFreeSize` read.
- **Generated paths** are joined as plain strings, so a trailing or repeated `/` of `directoryPath` is dropped
  and a file name keeps the exact form you gave it, the same as on Android. The directory part of `/` is none.
- **Deleting a recording is not recursive.** Discarding a file (`cancel`, `release`) removes a regular
  file, a link or an empty directory at the path; a non-empty directory that replaced the file is left
  alone. Earlier versions removed such a directory tree on iOS.
- **`AVAudioRecorder`'s initializer is failable.** It returns `nil` with an `NSError` for settings
  CoreAudio rejects — an unusual sample rate and channel-count combination, say. Kotlin/Native binds
  it as non-null, so the `NSError` is captured explicitly and folded into
  `EngineFailure(PREPARE, cause)` rather than being left to crash on first use.
- **The bundle identifier** is the default subdirectory name. In a unit-test host or a command-line
  binary, where `CFBundleIdentifier` is absent, it falls back to `recordings`.

## Desktop (JVM)

Since 8.0.0. Capture goes through Java Sound (`javax.sound.sampled`), part of JDK 21, on macOS, Windows and Linux.
On macOS and Windows with JDK 22+, `DesktopAudioBackend.Auto` and `Native` use CoreAudio or WASAPI instead (see
"macOS native" and "Windows native" below; a run on JDK 22+ needs `--enable-native-access=ALL-UNNAMED` to stay free of
warnings). Linux with JDK 22+ and a running PulseAudio or PipeWire server uses PulseAudio (see "Linux native").
Elsewhere `Auto` and `JavaSound` behave the same and `Native` answers everything as unsupported
(`UNSUPPORTED_RUNTIME`). The two lists below describe Java Sound.

What works: the live stream, levels, custom processors, pause and resume, the device list, the choice of the system
default or a named device (`InputSelection.Device`), monitoring with `requireHeadphones = false`.

What does not:

- AAC files: `UnsupportedCodec`. WAV and FLAC files are written. Opus is not offered on desktop.
- Noise suppression, echo cancellation, gain control and voice isolation: `UnsupportedProcessing`. What the operating
  system itself does to the signal is not visible to Java, so the read-back says `Applied.Unknown`.
- Device audio: `UnsupportedSource`.
- A choice of input by kind (built-in, wired, Bluetooth): `InputUnavailable`. Java Sound tells no device kinds, and
  monitoring that requires headphones is refused for the same reason.
- A sample rate the device does not take under `RateConversion.PlatformOnly`: `UnsupportedFormat`. With
  `AllowLibraryResampler` the recorder opens 48 or 44.1 kHz and converts. A channel count it does not take is always
  converted by the recorder.
- Monitoring with `requireHeadphones` on the native hosts works when the default output is a wired headphone jack; a
  built-in speaker is `HARDWARE_ABSENT`, and a USB, Bluetooth or unknown output, which may be a speaker, is
  `PLATFORM_CANNOT`.

Behavior to know about:

- **Permission is never reported.** On macOS the permission prompt belongs to the launching application, which needs
  `NSMicrophoneUsageDescription` in its bundle and, when it runs under the hardened runtime (a notarized application),
  the `com.apple.security.device.audio-input` entitlement. A denied application reads exact zeros; Windows with "Let
  desktop apps access your microphone" switched off is expected to do the same. When the first two seconds are exact
  zeros the recorder reports `InputSilenced(true)`, and takes it back when sound arrives. It is a heuristic for all of
  these: a muted or idle virtual input looks the same, so it is only reported and never ends a recording, whatever the
  `InterruptionPolicy`.
- Java Sound reports no device changes. A lost device is noticed when a chosen (`InputSelection.Device`) one leaves the
  device list, or when the line keeps returning nothing for about two seconds or does not return for four. Under `DeviceLossPolicy.FollowSystem` the system default is opened instead, under `Stop` the recording
  ends. A change of the system default is not followed.
- The device list is read every two seconds while somebody collects it.
- Without an explicit `RecordingStorage` path the recorder uses the user's data directory
  (`~/Library/Application Support`, `%APPDATA%`, `$XDG_DATA_HOME` or `~/.local/share`) and, under it, the name of the
  main class or jar the JVM was started with.

### macOS native (JDK 22+)

- The system converts the microphone, and device audio, to the requested rate (`AudioConverter`);
  `ActualFormat.deviceSampleRate` is the device's own (usually 48 kHz). A conversion the system cannot make is
  `UnsupportedFormat`.
- Noise suppression and echo cancellation come only together, and gain control only with both: a request for one of the
  three alone, or for gain control with just one of the others, is `UnsupportedProcessing`. Voice isolation is
  unsupported.
- Echo cancellation removes only what the voice unit plays itself. While a voice recording runs, the first
  voice-communication playback of the process on the default output goes through it; other playbacks, and one on a named
  device that is not the default output, are not cancelled. Switching the playback over leaves a short gap in it.
- Other applications are turned down as little as the system allows while the voice unit runs.
- Device audio of `ThisApp` or of a `Process` needs that process to be playing when the recording is prepared; macOS
  knows no audio object for a silent one, and the source is `InputUnavailable`.
- A choice of input by kind works. Device audio needs macOS 14.2 and delivers the system's stereo float format.
- One process is captured without its children only: `DeviceAudioScope.Process` needs `includeChildren = false`, the
  default `true` is `UnsupportedSource`. Windows is the other way round, so portable code chooses by the answer of
  `AudioInputs.support`. What the whole-system scope contains differs too: see each platform's notes.
- The permission is reported, and `prepare()` asks for it while it is undecided.

### Windows native (JDK 22+)

- The system converts the microphone to the requested rate; `ActualFormat.deviceSampleRate` is the device's mix
  rate (usually 48 kHz). A processed capture is the exception, see below.
- A recording on the default device follows it to another one, keeping the rate and channels it started with.
- A processed (voice) capture holds the microphone only while it records, and its audio carries no capture time.
- Noise suppression, echo cancellation and gain control come from the Voice Capture DSP, which gives mono at 8000,
  11025, 16000 or 22050 Hz only; a processed request at another rate or in stereo is `UnsupportedFormat`. Voice
  isolation is unsupported.
- A choice of input by kind works. Device audio is converted to the requested rate the same way; one process needs build
  20348 and is captured with its children only (`includeChildren = false` is unsupported). The system scope includes
  this app's own sound.
- The permission is read from the privacy switches; Windows shows no prompt.

On one Windows PC (build 26300, over SSH, no microphone and only a virtual output), device listing, the permission read,
silent playback, loopback and process loopback, the settings of the Voice Capture DSP and AAC writing were run for real.

### Linux native (JDK 22+, PulseAudio or PipeWire)

- Needs `libpulse.so.0` and a running sound server (PipeWire serves through `pipewire-pulse`); without them the recorder
  uses Java Sound.
- Any sample rate and channel count the server takes: it converts.
- A choice of input by kind works where the server tells the bus of a device (USB, Bluetooth, built-in).
- Device audio is the whole system only (the monitor of the default output); one application cannot be captured.
  It follows a new default output within about three seconds, and what was not captured meanwhile is reported as lost.
- No voice processing: noise suppression, echo cancellation and gain control are unsupported. A system echo-cancel
  module, if the user loaded one, appears as an input device like any other.
- The permission is not reported; there is no AAC encoder.

None of the desktop behaviour has been observed on a real microphone: the tests drive fakes. On one Mac, device listing,
the permission read, silent playback and AAC writing were run for real. The Linux host was run in containers
with null sinks and no sound hardware, against PulseAudio and against PipeWire 1.4 through `pipewire-pulse`: devices,
capture, playback, following the default output, device removal and server loss.

## When the system ends a recording

*Since 2.2.0.* The recorder moves `state` on its own when the platform ends a recording, to
`Interrupted` (file finalized) or `Failed(RecordingLost)` (not). Before 2.2.0 such a failure was
deliberately not surfaced and appeared only when `stop()` failed, with the state stuck on
`Recording` and `elapsed` still counting; that is no longer so. The common behaviour — first event
wins, a running `stop()`/`cancel()` wins over an event, `elapsed` frozen, `level` zero — is in
[`03-guide.md`](03-guide.md#when-the-system-ends-a-recording). What differs per platform:

### Android

- **Sources.** `MediaRecorder.OnErrorListener` (`MEDIA_ERROR_SERVER_DIED`,
  `MEDIA_RECORDER_ERROR_UNKNOWN` → `EngineDied`), `OnInfoListener` (`MAX_FILESIZE_REACHED` →
  `StorageLow`; `MAX_DURATION_REACHED` cannot fire, no duration limit is ever set), and — API 29+ —
  `AudioRecordingMonitor`. The error and info callbacks arrive on the Looper of the thread that
  created the recorder or the main Looper; the library never depends on which. The silencing
  callback is registered with a direct executor, so it runs on `AudioRecordingMonitorImpl`'s own
  `HandlerThread` — not on a binder thread and not on an application Looper. Every callback only
  forwards, and the recorder's listener never blocks, so none of this matters to you; it matters
  only if you read a stack trace. A callback is delivered only to the listener that was registered
  when it was installed, and only while its recorder is the engine's current one.
- **Backgrounding records silence; it does not stop the recording.** Since Android 10 an app that
  captures from the background without a microphone foreground service keeps its `MediaRecorder`
  running and gets silence. The library reports this as `Interrupted(MicrophoneSilenced)` once the
  input has stayed silenced for about 400 ms, with `elapsed` frozen where the silencing began. A
  call or another app with capture priority does the same.
- **API 24–28 cannot detect it.** There is no silencing callback below API 29. A recording
  silenced there simply records silence; nothing is reported. On those versions keep the app in the
  foreground or run the microphone foreground service the platform asks for.
- **Focus callbacks are not the answer.** `AudioManager` audio focus is about playback; it does not
  tell a recorder that its input was taken. Earlier versions of these notes suggested watching it —
  do not.
- **Free space.** `setMaxFileSize(usable − reserve)` is set at prepare as a backstop, and free space
  is also polled every two seconds while recording (at most four apart), independent of
  `durationUpdateInterval`. Below the reserve the recording is
  finalized as `Interrupted(StorageLow)` while there is still room to close the file. The reserve is
  half of `minimumFreeSpaceBytes`, but at least 2 MiB (an MPEG-4 file's index grows with the
  recording and a very long one needs a few hundred kilobytes, so 2 MiB is a margin) and never more
  than `minimumFreeSpaceBytes` itself. The poll interval is counted per recording, from `start()`,
  not per resume, so a user who pauses and resumes more often than every two seconds is still
  checked. `minimumFreeSpaceBytes = 0` switches the poll and the size limit off. A size limit
  below 64 KiB is never handed to `MediaRecorder` (it rejects anything up to 1 KiB): when the
  volume has less than that left beyond the reserve, the limit is simply omitted and the poll
  remains the protection. `prepare()` still fails only when free space is below the minimum.
  `MAX_FILESIZE_REACHED` can also fire when the library set no limit that was reached: MPEG-4
  recording has an implicit one, the largest file the volume holds (about 4 GiB on FAT32, which a
  `directoryPath` on removable storage can be). It is reported as `StorageLow` all the same — the
  recording did end because of the size of the file. **UNVERIFIED:** whether `MediaRecorder` leaves a finalized file after
  `MAX_FILESIZE_REACHED` and whether `stop()` throws afterwards is to be confirmed on devices. If
  `stop()` fails, the outcome is `Failed(RecordingLost(StorageLow, cause))`.
- **M4A vs AAC durability.** An MPEG-4 (M4A) file keeps its index at the end and is usually
  unplayable if it could not be finalized; an AAC (ADTS) file is a sequence of independent frames
  and usually plays up to the point it was cut. If crash-safety of long recordings matters more
  than the container, record `AudioFormat.AAC`.

### iOS

- **Sources.** The recorder's delegate (`audioRecorderEncodeErrorDidOccur`, and
  `audioRecorderDidFinishRecording(successfully: false)` that our own `stop()` did not cause →
  `EngineDied`); `AVAudioSessionInterruptionNotification` with type *began* →
  `AudioSessionInterrupted` (a call, Siri, an alarm, another app); an interruption that *ended* is
  ignored — nothing resumes by itself, so a consumer that wants to record again retries when the
  user acts, or observes `AVAudioSessionInterruptionNotification` itself; `AVAudioSessionMediaServicesWereResetNotification` →
  `EngineDied`.
- **Suspension.** An app suspended while recording without the `audio` background mode is
  interrupted with reason *appWasSuspended*, but iOS delivers that notification **only when the
  app returns** to the foreground. A long recording in the background therefore needs the `audio`
  background mode, or must be stopped when the app goes to the background; otherwise the first the
  library hears of it is on return, as `Interrupted(AudioSessionInterrupted)`. The duration is
  measured up to the moment the library *observed* the interruption, on return — nothing in the
  module knows when the suspension began — so the file holds audio up to when the interruption was
  observed, **not** up to the moment it began: the duration can include the time the app was
  suspended (a stretch with no audio in the file), and whether the monotonic clock advances during
  suspension is unverified. A consumer that needs it exact should stop the recording when the app
  goes to the background. (For a call, Siri or an alarm the notification arrives when the
  interruption begins, and the difference is negligible.)
- **UNVERIFIED — finalizing after an interruption.** `AVAudioRecorder.stop()` never throws, and
  whether it produces a valid, playable file after the system deactivated the session is **to be
  confirmed on a device**. The library calls it and reports `Interrupted` if it returns; if the
  file turns out to be unplayable the honest outcome is `RecordingLost`, and no API change is
  needed — only this note.
- **Free space** is polled from `NSFileSystemFreeSize` every two seconds (at most four apart, independent of
  `durationUpdateInterval`), counted per
  recording rather than per resume, and ends the recording as `Interrupted(StorageLow)` below the
  reserve, exactly as on Android; there is no platform size limit to set, so the poll is the only
  protection.
- **Audio session while interrupted.** `stop()`, `cancel()` and `release()` give back the recorder's
  hold on the shared session; if no player holds it, the session is deactivated with
  `NotifyOthersOnDeactivation`, so other apps' audio resumes between your segments. `release()` that
  lands while a `stop()` or an event is still being finalized hands the native recorder to that
  finalization, which gives the hold back when it completes. Until then another recorder's `prepare()`
  is refused.
- **M4A vs AAC durability** is the same as on Android: prefer `AudioFormat.AAC` for long recordings
  when a file that survives being cut matters more than the container.

### Questions that come up

- **iOS: can I `prepare()` during a call?** No: while another app holds the audio session (a phone
  call, FaceTime), `prepare()` fails with `EngineFailure(PREPARE)` and the platform's reason as the
  cause. The library ignores the "interruption ended" notification and never retries, so try again
  when the user acts, or observe `AVAudioSessionInterruptionNotification` in your app and prepare
  when it says the interruption ended.
- **Android: can I restart a recording in the background?** Preparing again while the app is in the
  background without a microphone foreground service gives you a recording that is silenced from the
  first frame; each one ends as `Interrupted(MicrophoneSilenced)` after the debounce, producing a
  file of silence. Do not restart automatically in the background: start the foreground service
  first, or wait for the user to come back.
- **Do other apps get their audio back between segments?** On iOS yes: `stop()` and `release()`
  deactivate the session with `NotifyOthersOnDeactivation`, which is what lets a paused music app
  resume — unless a player of the suite is still loaded, or you pass `managesAudioSession = false`. On Android
  `MediaRecorder` does not touch audio focus either way.

## Input level

`AudioRecorder.level` and `AudioRecorder.levelSamples` are built from one reading per platform,
converted to dBFS and mapped onto `0f..1f` by the same common code, so the two platforms draw the
same bar for the same voice. The mapping is `0f` at or below `levelFloorDbfs`, `1f` at 0 dBFS, and
linear in decibels between; `NaN` reads as silence.

- **Android.** The reading is `MediaRecorder.getMaxAmplitude()`: the peak 16-bit sample, `0..32767`,
  across all channels, **since the previous call**. The first call after recording starts only
  primes that window, which is why the recorder discards it and publishes the first value one
  interval later. The amplitude is converted with `20 * log10(amplitude / 32767)`, so `0` is digital
  silence (minus infinity) and `32767` is 0 dBFS. The call throws outside the recording state; the
  engine turns that into "no answer" rather than letting it escape, since it can land just after a
  pause, stop, or release.
- **iOS.** `AVAudioRecorder.meteringEnabled` is set to `true` in `prepare()` and left on. It is a
  flag on a pipeline that runs anyway and costs nothing measurable, and it avoids toggling it on a
  live recorder. Whether anything is read is decided by the recorder: `updateMeters()` and
  `peakPowerForChannel` are called only while `level` or `levelSamples` is collected. The value
  published is the maximum of `peakPowerForChannel` over the configured channel count, already in
  dBFS.
- **Sampling is serialized with the transitions.** Each `peakDbfs()` call runs under the recorder's
  lock, behind the meter's epoch, so it can never overlap the `stop()` or `release()` that ends the
  session — `AVAudioRecorder` documents no thread safety. The call is cheap enough that running it
  on whichever thread holds the lock costs nothing noticeable.
- **`release()` is synchronous.** It stops the platform recorder, frees the engine and, on iOS,
  deactivates the audio session (blocking IPC) inline on the calling thread, unless a finalizer or an
  in-flight `prepare()` already owns the engine. That is the price of returning with the microphone
  actually free, which a consumer that creates a new recorder right away depends on; expect tens of
  milliseconds on the main thread. No other thread can be left waiting on the recorder's lock
  meanwhile.
- **Peak, not average.** iOS also offers `averagePowerForChannel`. It is not used, because
  Android's reading is a peak, and the same voice would otherwise draw a visibly different bar on
  each platform.
- **Devices differ.** Automatic gain control and the microphone's own sensitivity are applied before
  either platform's meter, so the same sound can read a few decibels apart across devices. The
  default floor leaves room for that; tune `levelFloorDbfs` if your users' rooms are unusually loud
  or quiet.
- **No permission of its own.** The meter reads the recording that `RECORD_AUDIO` / microphone
  access already allows; there is nothing extra to declare.

## Behavior that is identical on both platforms

Everything else, because it lives in common code and is covered by one shared suite that runs on
both targets: the transition table, permission and storage pre-checks, path generation, elapsed-time
accounting across pause and resume, the dBFS-to-`0f..1f` mapping and subscription-driven metering of
`level` and `levelSamples`, deletion of abandoned files, retention of completed ones, cancellation
of an in-flight `prepare` (including the ownership fence that stops a released recorder's late
`prepare` tail from deleting the file of a newer recorder that reuses the same explicit path),
release idempotency, the fact that no public method throws, and
everything that follows an event once the engine has reported it: the debounce of a silenced input,
the free-space watchdog, which state each event produces, that a running `stop()`/`cancel()` wins,
and that a `release()` during a finalization leaves the platform recorder to it. Only the mapping of
platform codes and the registration of the callbacks are platform code, with their own tests; the
platform recorders themselves (`MediaRecorder`, `AVAudioRecorder`) are not driven by the shared
suite, which uses a scripted engine, so the finalize-after-interruption behaviour above remains
unverified.
