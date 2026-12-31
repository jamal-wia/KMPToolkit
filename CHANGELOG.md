# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project
adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html) — with one addition: **before
1.0.0**, a breaking API change is called out explicitly under its own `Breaking` heading rather than
silently folded into `Changed`, since minor version bumps are not yet a compatibility guarantee.

## [8.1.0] - <date at release>

### What you need now

- **Android: `compileSdk` 37.1 or newer, for every Android artifact of the suite** (was 37.0). Compose 1.13 needs it, and
  every Android library of the suite is now compiled with it and states it as its own minimum. With the Android Gradle
  plugin:

  ```kotlin
  compileSdk {
      version = release(37) {
          minorApiLevel = 1
      }
  }
  ```

  The minimum Android Gradle plugin (9.1.0), `minSdk` (24) and `targetSdk` choice are unchanged.
- The minimum Kotlin version (all platforms) and Xcode version are those of 8.0.0.

### Changed

- Compose Multiplatform 1.13.0 (was 1.12.2) in the Compose modules, and Compose Multiplatform material3 1.13.0 (was
  1.9.0) in `kmptoolkit-logging-overlay`. Compose 1.13 has breaking changes of its own, listed in its
  [release notes](https://github.com/JetBrains/compose-multiplatform/releases/tag/v1.13.0).
- On Android this means Jetpack Compose 1.13.0 and, with `kmptoolkit-logging-overlay`,
  `androidx.compose.material3` 1.5.0 (was 1.4.0). material3 1.5.0 changes APIs your own code may use, among them
  `ToggleButton` and `Slider`, and adds inset focus rings; see the
  [material3 release notes](https://developer.android.com/jetpack/androidx/releases/compose-material3).
- On desktop, Compose `ui` now brings the Skia native libraries of every desktop system
  (`skiko-awt-runtime-all`, about 45 MB). The Compose Gradle plugin removes the ones you do not package for; a fat jar
  built without it keeps them all. `compose.desktop.currentOs` is deprecated and can be dropped.
- `kmptoolkit-hijri` brings `kotlinx-datetime` 0.9.1 (was 0.8.0). Its own API is unchanged. If your code uses
  `kotlinx-datetime` directly, read the
  [0.9.0 changes](https://github.com/Kotlin/kotlinx-datetime/releases): among them, `TimeZone.currentSystemDefault()`
  and `TimeZone.of` are deprecated in favour of `TimeZoneContext.System`, `TimeZone.toString()` no longer returns the
  bare identifier, and `LocalDateTime.toInstant(timeZone)` without a `TransitionHandler` is deprecated.
- Other libraries of your app can be affected too: `kotlinx-datetime` 0.9 is not binary compatible with libraries
  compiled against 0.6.x or older, which can fail at run time, for example with `NoSuchMethodError` on
  `LocalDate.month`. Update such libraries. 0.9.1 also replaces a `0.8.0-0.6.x-compat` selection of yours; if a library
  still needs `kotlinx.datetime.Instant` or `Clock`, select the
  [compatibility release](https://github.com/Kotlin/kotlinx-datetime#deprecation-of-instant) `0.9.1-0.6.x-compat`.

### Fixed

- `kmptoolkit-audio-recorder` (iOS 17 and newer): unplugging or losing a headset no longer ends a recording. The
  interruption the system posts for the disconnected route is not treated as one: the audio session is taken back, the
  input restarted on what is left, the time without input reported as `RecordingEvent.AudioLost`, and the new input as
  `RecordingEvent.InputChanged`. A recording of the app's own audio goes on the same way. With an app-owned audio
  session it stays an interruption.
- `kmptoolkit-audio-recorder`: `preferNoSystemAlertInterruptions` was silently dropped for combined microphone and
  device-audio sources.
- `kmptoolkit-audio-recorder` (iOS): a pause that releases the input no longer takes the restored session category for
  the loss of a chosen device. A loss during such a pause is now found on `resume()`.
- `kmptoolkit-audio-recorder` (iOS, desktop): `resume()` after a chosen device was lost records on the system's default
  where the device is still gone, instead of failing.

### Added

- `kmptoolkit-audio-recorder`: `InterruptionRules` and `InterruptionAction`, and a second `RecordingRequest`
  constructor that takes them in place of `interruption` and `deviceLoss`: stop, pause or continue, separately for a
  taken input, a phone call (Android) and a lost input device.
- `kmptoolkit-audio-recorder`: `InputStart` for `AudioSources.microphone(input, start)`: begin at once, wait for the
  wanted input and fall back, or wait and fail. `release()` ends such a wait.
- `kmptoolkit-audio-recorder-testing`: `ScriptedAudioInput.bluetoothLinkDelay` and
  `FakeAudioRecorder.simulatePause`. An unplugged headset that records is now told to the recorder as a lost input.
  With a start or a link delay, a scripted `BluetoothHeadset` fails at once without a connected headset, as the
  platforms do.

## [8.0.0] - 2026-12-29

8.0.0. The audio recorder is rebuilt around a PCM pipeline and captures on Android, iOS and desktop, a live audio
player joins the audio player, the iOS audio and video modules share one audio session, and the permission flow is
reshaped around the moments an app explains. New: alarm clocks in the scheduler, and alarms that ring until stopped
(`kmptoolkit-scheduler-ringing`). Migration recipes:
[`docs/kmptoolkit-audio-recorder/07-migrating-to-8.md`](docs/kmptoolkit-audio-recorder/07-migrating-to-8.md),
[`docs/kmptoolkit-video-player/07-migrating-to-8.md`](docs/kmptoolkit-video-player/07-migrating-to-8.md) and
[`docs/kmptoolkit-permission/08-migrating-to-8.md`](docs/kmptoolkit-permission/08-migrating-to-8.md).

### Breaking

- The toolkit is built with Kotlin 2.5.0 (was 2.4.21), which raises the minimum of its consumers:
  - iOS: Kotlin 2.5.0 or newer. An older compiler refuses the published libraries ("Incompatible ABI version 2.5.0").
    Kotlin 2.5.0 is made for Xcode 27.0 and needs an Apple silicon Mac; of this suite only
    `kmptoolkit-scheduler-ringing` itself requires Xcode 27.0.
  - Android and desktop (JVM): Kotlin 2.4 or newer; `kotlin-stdlib` in your dependency graph moves to 2.5.0.
  - With Kotlin 2.5.0 a dropped `StorageResult` (`kmptoolkit-storage`) is a warning by default, and an error under
    `allWarningsAsErrors`: handle it, or write `val _ = ...`.
- `kmptoolkit-permission` (Android): behaviour change. `request` (single and several) now asks the system for a runtime
  permission that reads `PermanentlyDenied`, because "Ask every time" picked in system settings reads the same and the
  dialog does appear then. A permanent denial is answered at once with nothing on screen, the status stays
  `PermanentlyDenied` and nothing is stored. Code that relied on such a request never reaching the system (or the
  `PermissionRequestHost`) sees it now. Roles, special accesses, device admins and the notification switch are
  unchanged.
- `kmptoolkit-permission`: behaviour change. After a settings-only trip, `PermissionRequestFlow.refresh()` and `start()`
  make one request before reporting "still missing after settings" when the status is still `PermanentlyDenied` and the
  permission may prompt (Android runtime dialog permissions), so `refresh()` can show a dialog there. New:
  `PermissionController.mayPromptWhenPermanentlyDenied` (default `false`; a decorator forwards it). With
  `ExplanationPolicy(settingsOnly = false)`, `start()` makes that request instead. Call `request` on a user's action
  only: from a resume callback it can now repeat without end.
- `kmptoolkit-permission-testing`: new `FakePermissionController.setMayPromptWhenPermanentlyDenied`, off by default.
- `kmptoolkit-scheduler`: `AlarmScheduleResult` gains `AlarmClock` and `FellBack` and the `Armed` and `StandardArmed`
  supertypes, and
  `AlarmFailure` gains `AlarmClockNotAvailable`, so an exhaustive `when` over either needs the new branches. They are
  only answered to an alarm that asks for `AlarmDelivery.AlarmClock`. `ScheduledAlarm` has a new last property,
  `delivery`, and `kmptoolkit_alarm_delivery` is now a reserved name that `AlarmSchedulerConfig` rejects.
  Source compatible for Kotlin callers otherwise, but binary incompatible: code compiled against 7.x that builds or
  copies a `ScheduledAlarm` or calls `createAlarmScheduler` must be recompiled. Swift callers, who get no Kotlin
  defaults, now pass `delivery` to `ScheduledAlarm` and `alarmClockEngine` (`nil` for none) to `createAlarmScheduler`.
- `kmptoolkit-permission` (iOS): `IosPermission` gains `Alarms`, so an exhaustive `when` over it needs the new
  branch, and `IosPermissionOptions` has a new last property, `alarmAuthorization`. Source compatible for Kotlin
  callers otherwise, but binary incompatible: code compiled against 7.x that builds or copies `IosPermissionOptions`
  must be recompiled, and Swift callers pass `alarmAuthorization` (`nil` for none).
- `kmptoolkit-audio-recorder`: `AudioRecorder` is rebuilt. `prepare(RecordingRequest)` returns `PreparedRecording`;
  `stop()` returns `RecordingResult`; `levelSamples` is replaced by `levelReadings`; `audio`, `events`, `input` and
  `processing` are new; implementing the interface needs the `ToolkitInheritanceApi` opt-in.
- `kmptoolkit-audio-recorder`: `RecorderState` carries a `RecordingId` instead of an output path and gains `Armed` and
  `WaitingForSound`; `Completed` and `Interrupted` carry a `RecordingResult`, `Failed` a partial result; `outputPath`
  is removed and `isActive` includes `WaitingForSound`.
- `kmptoolkit-audio-recorder`: `RecordedFile` is now one file (or part) of one output: `duration` is replaced by
  `frames` (divide by the recording's sample rate), and it is no longer a data class (`copy` and `componentN` are
  removed). `AudioRecorderConfig`,
  `AudioFormat`, `RecorderError.RecordingLost` and `InterruptionReason.StorageLow` are removed; low space now ends the
  file outputs with `OutputError.StorageLow` and the recording goes on. The raw ADTS `.aac` output is gone (use M4A,
  Opus or FLAC), and Android M4A is now encoded from PCM by `MediaCodec`.
- `kmptoolkit-audio-recorder`: `RecorderError.UnsupportedFormat` now carries `requested: CaptureFormat` and
  `reason: Unsupported`, `InterruptionReason.AudioSessionInterrupted` is a class carrying `wasSuspended`, and both
  types have new cases (`MicrophoneBusy`, `UnsupportedProcessing`, `UnsupportedSource`, `UnsupportedCodec`,
  `InputUnavailable`, `OutputOpenFailed`, `StartRefused`; `InputDeviceLost`, `ProjectionStopped`).
- `kmptoolkit-audio-recorder`: `createAudioRecorder` no longer takes a configuration:
  `createAudioRecorder(context, coroutineContext)` on Android, `createAudioRecorder(managesAudioSession,
  coroutineContext)` on iOS. A positional iOS call that passed only a context names it now; Swift call sites pass both.
  The `MediaRecorder` and `AVAudioRecorder` engines are
  removed.
- `kmptoolkit-audio-recorder`: on every platform only one recorder of the process can hold the microphone (a recording
  that uses no microphone, such as device audio only, is not counted). While the first is prepared, `prepare()` of a
  second one fails with `MicrophoneBusy`.
- `kmptoolkit-audio-recorder-testing`: `FakeAudioRecorder` is rewritten for the new interface:
  `failNextOperationWith` is `failNext(operation, error)`, `emitLevel` takes a `LevelReading`, `advanceElapsed` is
  replaced by `emitChunk`, and `simulateRecordingLost`, `preparedPaths` and `completedRecordings` are removed
  (`requests` lists what was prepared).
- `kmptoolkit-files`: `FileAccess` gains the abstract `openWriter(path, expectedSize)` and `createWriter(path,
  options)`. A custom implementation must add them; a decorator written with `by delegate` forwards them. The
  `@ToolkitInternalApi` SPI gains `FileSystemOps.openForWrite` and `WritableFile.writeAt` and `size`.
- `kmptoolkit-files-testing`: `FakeOperation` gains `OpenForWrite` (an exhaustive `when` over it needs a branch), and
  `FileAccessContract` checks `openWriter`, so a custom implementation that runs the contract must keep it.
- `kmptoolkit-audio-recorder`, `kmptoolkit-audio-player`, `kmptoolkit-video-player` (iOS): one coordinator now owns the
  audio session. A player loading during a recording keeps `PlayAndRecord` instead of switching to `Playback`, and
  releasing the last holder restores the category, mode and options found before (a player used to leave the session in
  `Playback`). A session the system refuses to configure or activate is no longer ignored: an audio or video play is
  refused (`AudioPlayer.playRefusalFlow`, `VideoPlayer.playRefusalFlow`).
- `kmptoolkit-permission`: `PermissionRequestFlow` is reshaped. The states `AwaitingRationale`,
  `AwaitingSettings`, `Denied` and `Unavailable` are replaced by `AwaitingExplanation(moment, next)`,
  `AwaitingReturnFromSettings(trip)` and `NotGranted(reason)`, and `Requesting` is now a data class carrying the
  `RequestSurface`. `rationaleAcknowledged()`, `rationaleDismissed()`, `settingsDeclined()` and
  `openSettings()` are removed (`explanationAccepted()`, `explanationDeclined()`).
- `kmptoolkit-permission`: `refresh()` keeps a `NotGranted` the user chose instead of clearing it, and remembers a
  settings trip; `Restricted` is no longer merged into `Unavailable`.
- `kmptoolkit-permission`: `refresh()` from `Idle` only picks up a usable grant: it no longer raises an explanation
  or reports `Unavailable`. A request cancelled while a system screen is up leaves the flow at
  `AwaitingReturnFromSettings(BeforeSettingsScreen)`.
- `kmptoolkit-permission`: a device without the hardware ends the flow at `NotGranted(HardwareAbsent)` without
  asking (`hardwareAbsent = AvailabilityHandling.Ignore` asks as before). iOS motion without hardware moved from
  status `Unavailable` to availability `HardwareAbsent`.
- `kmptoolkit-permission`: Android requests that open a system screen (Android 11+ background location among them)
  stop at `BeforeSettingsScreen` by default. On iOS, a location permission missing while Location Services
  are off (refused or never asked) stops at the service moment without asking, whatever `serviceDisabled` says.
- `kmptoolkit-permission` (Android): a `SystemScreenLauncher` can receive the new `ServiceSettingsScreen` kind.
- `kmptoolkit-permission`: the new `DeviceService.Nfc` value, `CommonPermission` entries and sealed cases of
  `PermissionAvailability`, `ExplanationMoment` and `NotGrantedReason` break an exhaustive `when` without `else`.
- `kmptoolkit-permission-testing`: from `Limited`, `FakePermissionController` changes nothing on `scriptRequest`
  alone; add `setRequestSurface(permission, RequestSurface.SystemDialog)`.

### Added

- `kmptoolkit-permission` (iOS): `IosPermission.Alarms` (`ALARMS`, `NSAlarmKitUsageDescription`, iOS 26+) for the
  AlarmKit authorization. AlarmKit is Swift-only, so the app supplies its two calls as an `IosAlarmAuthorization` in
  `IosPermissionOptions.alarmAuthorization`; without it the entry reads `Unavailable`.
- New artifact `kmptoolkit-scheduler-ringing` (Android, iOS): alarms that ring until stopped, with stop and snooze
  (`AlarmRinging`, `RingPresentationResolver`, `RingPresentation`). The interfaces only the library implements
  (`RingPlatformOptions`, `AndroidAlarmRinging`, `IosAlarmRinging`) need the `ToolkitInheritanceApi` opt-in to
  implement. Building for iOS needs Xcode 27.0 or newer.
  - Android: `createAlarmRinging` with a foreground service, sound, vibration, notifications with stop and snooze,
    `AndroidRingOptions`, `AlarmRingingListener`, a built-in full-screen ringing screen (restyled through the style
    `KMPToolkitRingingScreen`, or replaced with `RingScreen.Custom`), and a fallback notification where the service may
    not run.
  - iOS: ringing through AlarmKit (iOS 26+), with the Swift code inside the artifact. `createAlarmRinging` returns an
    `IosAlarmRinging` whose `engine` carries the scheduler's alarm clocks; it adds authorization, countdowns,
    time-of-day and weekly schedules, timers, pause and resume. Snoozes and countdowns need a widget extension in the
    app.
- `kmptoolkit-scheduler` (Android): `cancel` also drops an alarm whose broadcast is already on its way to its
  handler. The module now depends on `kmptoolkit-core` on Android too.
- `kmptoolkit-scheduler` (iOS): now depends on `kmptoolkit-core`, for the internal hook through which
  `IosAlarmRinging.schedule` replaces a pending notification.
- New artifact `kmptoolkit-scheduler-ringing-testing` (Android, iOS): `FakeAlarmRinging`, an `AlarmRinging` that rings
  when a test says so, records stop, snooze and cancel, and scripts a refused snooze and device problems.
- `kmptoolkit-scheduler`: per-alarm `ScheduledAlarm.delivery`. `AlarmDelivery.AlarmClock` is armed on Android with
  `AlarmManager.setAlarmClock`, with an `AlarmShowIntentResolver` for what the system's "next alarm" opens (the launcher
  activity by default), and `AlarmClockFallback` chooses between arming a standard alarm (`FellBack`) and changing
  nothing (`Failed(AlarmClockNotAvailable)`) when exact-alarm access is missing. The guide adds a ringing recipe.
- `kmptoolkit-scheduler` (iOS): `AlarmClockEngine`, the new last parameter of `createAlarmScheduler`, arms
  `AlarmDelivery.AlarmClock` with a mechanism you supply; one id stays one alarm across it and the notifications.
  Without an engine an alarm clock is `NotConfigured`.
- `kmptoolkit-scheduler-testing`: `RecordingAlarmScheduler` answers `AlarmClock` by default for an alarm that asks for
  one.
- `kmptoolkit-permission`: `ExplanationPolicy` chooses which of nine moments stop the flow (before the first
  request, after a refusal, settings only, still missing after settings, before a system screen, partial grant,
  restricted, service disabled, hardware absent); `requiresFullAccess`; typed `NotGrantedReason`s; `restore()`,
  `toSavedString()` and `fromSavedString()`.
- `kmptoolkit-permission`: `PermissionController.availability`, `requestSurface` and `openServiceSettings` (with
  default bodies), `PermissionAvailability` (with `readsAsRefusal`), `DeviceService`, `RequestSurface`, and
  `ServiceSettingsScreen` on Android.
- `kmptoolkit-permission`: `CommonPermission.NotificationChannel(channelId)` and `CommonPermission.Nfc`, with
  `DeviceService.Nfc`, `PermissionAvailability.NotificationChannelDisabled` (Android 8+), the moment and reason of the
  same name, and `ExplanationPolicy.notificationChannelDisabled`. Both switches are ignored unless the policy asks.
- `kmptoolkit-permission-compose`: new module (Android, iOS) with `rememberPermissionRequestFlow` and
  `PermissionExplanationHost`.
- `kmptoolkit-permission-testing`: `setAvailability`, `defaultAvailability`, `availabilityChecks`,
  `setRequestSurface`, `openedServiceSettings` and `serviceSettingsAvailable`.
- `kmptoolkit-audio-recorder` (iOS 14.5+): `RecordingRequest.preferNoSystemAlertInterruptions` (off by default) keeps
  banner calls and system alerts from interrupting a recording; `CaptureOption.NO_SYSTEM_ALERT_INTERRUPTIONS` is the
  refusal with an app-owned session.
- `kmptoolkit-audio-player`: `PlaybackRefusedException`, `AudioPlayer.playRefusalFlow`,
  `PlaybackEngineListener.onStartRefused` and `FakePlaybackEngine.startRefusal`: a play the system refuses is told apart
  from a file that cannot be played, and the source stays loaded.
- `kmptoolkit-video-player`: `PlaybackRefusedException`, `VideoPlayer.playRefusalFlow`,
  `VideoPlaybackEngineListener.onStartRefused`, `FakeVideoPlaybackEngine.startRefusal` and, on iOS,
  `createVideoPlayer(resumeOtherApps = ...)`, as for the audio player.
- `kmptoolkit-audio-recorder`: the guide shows how shared code asks for a speech signal with a fallback.
- `kmptoolkit-audio-recorder` (Android): `BluetoothCallMode.AVOID` on `BluetoothHeadset` and `ConnectedHeadset` asks for
  the headset without `MODE_IN_COMMUNICATION`, so that other apps' sound is not moved to the call path. Off by default.
- `kmptoolkit-audio-recorder`: the library resampler (`RateConversion.ALLOW_LIBRARY_RESAMPLER`, desktop, a second track
  at another rate) has a steeper anti-alias filter: a 16 kHz output is flat to 7 kHz (it was 11 dB down there) and still
  80 dB down from 8 kHz. It delays a 48 kHz input by 3 ms (was 1 ms) and costs about three times the CPU, which is
  still small.
- `kmptoolkit-audio-recorder`: `RecordingRequest.silencedGrace` (default 400 ms): how long a system silencing must last
  before it ends a recording under `InterruptionPolicy.STOP`. A followed Bluetooth headset whose link comes up late is
  asked for again (after 10 s and after 30 s) and used when it comes up.
- `kmptoolkit-audio-recorder`: `InputSelection.ConnectedHeadset(priority, preferHighQuality, switching)`, `HeadsetKind` and `HeadsetSwitching`
  (`STAY_WITH_CURRENT` keeps the headset in use when a better one arrives): record
  from whichever headset is connected (by default wired, then USB, then Bluetooth; the order and the kinds taken are the
  app's), else the built-in microphone, following arrivals and removals for the whole recording without restarting it.
  Android, iOS and the native desktop hosts. `kmptoolkit-audio-recorder-testing`: `ScriptedAudioInput.connectHeadset` /
  `disconnectHeadset` and the matching `ScriptStep`s.
- `kmptoolkit-audio-recorder`: `PlaybackPolicy.otherAppsRequired` (`false`: pause, stop or duck other apps where the
  platform can, never fail `prepare` for it) and `PreparedRecording.otherApps`.
- `kmptoolkit-core`: `BuiltInOutput`, `AudioOutputKind` and `OtherAppsAudio` (`core.audio`), the routing words the recorder
  and the live player share; the live player reports `LivePlaybackEvent.OutputChanged`.
- `kmptoolkit-audio-recorder`: a second concurrent collection of `PreparedRecording.audio` fails with
  `IllegalStateException` instead of silently splitting the chunks.
- `kmptoolkit-audio-recorder`: `AudioRecorder.support(request)` answers with the recorder's own configuration (desktop
  encoders, iOS session ownership), so it cannot disagree with `prepare` as a separately configured `AudioInputs` can.
  `FakeAudioRecorder.supportReport` sets the fake's answer.
- `kmptoolkit-audio-recorder-opus`, a new JVM-only artifact: Opus (`.opus`) recording on desktop through the pure-Java
  Concentus encoder (`com.plasmoverse:concentus`, BSD-3-Clause). Pass `OpusEncoding` to
  `createAudioRecorder(encoders = ...)`.
- `kmptoolkit-audio-recorder` (JVM): `createAudioRecorder` and `createAudioInputs` take `encoders: List<DesktopEncoder>`; a desktop recorder
  without the Opus artifact now answers `Codec.Opus` with `OPTIONAL_MODULE_MISSING`. `OggOpusStream` is
  `@ToolkitInternalApi` public for that artifact.
- A write that fails under an Opus file (Android, iOS, desktop) is reported as `OutputError.File`, such as
  `FileError.NoSpace`, as for WAV and FLAC.
- `kmptoolkit-audio-recorder` (desktop): a computer that slept during a recording is reported as
  `InterruptionReason.AudioSessionInterrupted(wasSuspended = true)` and follows `InterruptionPolicy`, on every host.

- `kmptoolkit-audio-recorder` (desktop, Java Sound): captures 32- or 24-bit integer audio where the line has no float,
  holds a second of audio in the line so that pauses of the JVM lose nothing, and reports only a busy line as
  `StartRefused(BUSY)`.
- `kmptoolkit-audio-recorder`, `kmptoolkit-audio-player` (desktop): `createAudioRecorder` and `createLiveAudioPlayer`
  take `applicationName`, the name a Linux sound server shows the app as and remembers its volume and device under.
  The default is the program name; a `VoiceCommunication` player is marked as a phone call (`media.role`).
- `kmptoolkit-audio-recorder`: the `jvm` target, also for `-testing`.
- `kmptoolkit-audio-player`: `LivePlaybackConfig.otherApps` (`OtherAppsAudio?`, in `kmptoolkit-core`, shared with the
  recorder's `PlaybackPolicy`: `STOP`, `PAUSE`, `DUCK`, `MIX`), followed on Android and iOS, with
  `LivePlaybackError.UnsupportedOtherApps` where a platform cannot follow it (an exhaustive `when` over
  `LivePlaybackError` needs a branch).
- `kmptoolkit-audio-player`: `LivePlaybackConfig.builtInOutput` (loudspeaker by default, so a voice reply no longer
  comes out of the Android earpiece) and `LivePlaybackError.UnsupportedOutput`; a recording's `PlaybackPolicy` wins
  while it records.
- `kmptoolkit-audio-recorder`: `RecordingRequest.privacySensitive` (Android 11; iOS answers it as supported since it
  holds by design; desktop refuses it), answered by `SupportReport.privacySensitive` and refused with the new
  `RecorderError.UnsupportedCaptureOption` (an exhaustive `when` over `RecorderError` needs a branch). The Android
  factory takes `attributionTag` (Android 12) for the system privacy records.
- `kmptoolkit-audio-recorder`: `RecordingRequest.inputSignal` (`InputSignal`: `AUTO`, `RAW`, `SPEECH`, `STANDARD`) chooses the
  signal of the microphone, and `ActualInput.signal` (`ActualSignal`: `RAW`, `SPEECH`, `COMMUNICATION`, `STANDARD`,
  `UNKNOWN`) tells the one that really opened. `AUTO` is today's behaviour (Android: `UNPROCESSED` where the device
  declares it, else `VOICE_RECOGNITION`; the call-tuned source with echo cancellation or noise suppression) and reports
  `SPEECH`, never `RAW`, when it has to fall back. `RAW`, `SPEECH` and `STANDARD` never fall back: what the platform cannot open is
  refused with `RecorderError.UnsupportedCaptureOption(CaptureOption.INPUT_SIGNAL, reason)` (a new `CaptureOption`
  entry), and a feature asked `ON` next to them with `UnsupportedProcessing(feature, COMBINATION_NOT_OFFERED)`.
  `SupportReport.inputSignals` answers in advance. Android offers both (`RAW` where the device declares
  `UNPROCESSED`); iOS and macOS offer `RAW` while the library holds the audio session (measurement mode) and report
  `COMMUNICATION` under voice processing; desktop `AUTO` and `STANDARD` and reports `STANDARD`. `STANDARD` is the plain
  microphone: Android `MIC` (what 7.0 recorded), the iOS session mode `default`. `kmptoolkit-audio-recorder-testing`:
  `ScriptedAudioInput.actualInput` scripts the signal, and `FakeAudioRecorder` and `ScriptedAudioInput` refuse an
  explicit signal their `SupportReport.inputSignals` marks unsupported.
- `kmptoolkit-audio-recorder`: `RecordingRequest.playback` (`PlaybackPolicy?`): the loudspeaker or the earpiece when
  no headset is connected, and whether other apps' audio stops, pauses, ducks or goes on. Without a policy every platform behaves as
  `PlaybackPolicy()`: loudspeaker, and other apps' audio paused wherever the platform can (iOS as in 7.x; Android now
  asks a transient audio focus; desktop and device-audio recordings leave it playing), never failing `prepare` for it.
  `OtherAppsAudio.MIX` keeps it playing. A required wish in a policy is honoured or refused
  (`SupportReport.playback`, `RecorderError.UnsupportedPlayback`); iOS applies it, Android routes a call's playback
  and holds the audio focus, desktop honours only loudspeaker with mixing, which it does anyway. `AudioOutputKind` in `PreparedRecording.output` and `RecordingEvent.OutputChanged` tells where playback goes
  (iOS, Android, desktop native hosts).
- `kmptoolkit-audio-recorder`: `InterruptionReason.BuiltInMicrophoneMuted`; on iOS, stereo from the built-in
  microphones for a 2-channel request where the hardware has it.
- `kmptoolkit-audio-recorder`: the recording request (`RecordingRequest`, `AudioSources`, `CaptureFormat`,
  `ProcessingRequest`, `InputSelection`, `RecordingOutputs` and the policies) and its read-back and results
  (`PreparedRecording`, `RecordingEvent`, `RecordingResult`, `AudioChunk`, `LevelReading`, `SupportReport`,
  `AudioInputs`, `wav.PcmFormat`). One recording gives any mix of a live chunk stream, WAV, FLAC, AAC and Opus files
  (split by duration or size, one file per separate track), level and silence readings, a custom processor and
  monitoring, with pause, pre-roll and start-on-sound. Generated Opus files are named `.opus`.
- `kmptoolkit-audio-recorder`: `PreparedRecording.audio` is the stream of that one recording, buffered from `prepare`
  and completed after its last chunk. The chunks of a pre-roll or of the sound that fired a trigger no longer
  overflow the buffer of a collector: `StreamOutput.bufferedChunks` counts on top of them.
- `kmptoolkit-audio-recorder`: `CaptureFormat.rateConversion` defaults to `RateConversion.ALLOW_LIBRARY_RESAMPLER`, so
  a request for a rate the hardware does not open works everywhere and `ActualFormat.resampledFrom` tells;
  `RateConversion.PLATFORM_ONLY` is the strict mode.
- `kmptoolkit-audio-recorder`: `Toggle.IF_AVAILABLE` applies a processing feature where the platform has it and is never
  refused; `ProcessingRequest.VoiceCommunication` asks that way, `VoiceCommunicationStrict` keeps the refusal.
- `kmptoolkit-audio-recorder`: `AudioChunk.sampleRate`, `startTime`, `toPcm16LittleEndian()` and `toShortArray()`;
  `RecordingResult.preRollFrames` and `preRoll` tell where the recording was started.
- `kmptoolkit-audio-recorder`, `kmptoolkit-audio-player`: `AudioRecorder`, `AudioInputs` and `LiveAudioPlayer` are
  `AutoCloseable` (`close()` is `release()`); `LiveResult` has `getOrNull()`, `errorOrNull()` and `isSuccess`. In every
  factory `managesAudioSession` and `backend` come before `coroutineContext`.
- `kmptoolkit-core`: `core.audio.Unsupported` and `UnsupportedCode`, the typed reason shared by the recorder and
  by `LivePlaybackError.UnsupportedFormat`.
- `kmptoolkit-audio-recorder` (iOS): `BroadcastAudioForwarder(appGroupIdentifier, writeWav, writeFlac)`, so that a
  Swift broadcast handler needs no Kotlin wrapper.
- `kmptoolkit-audio-recorder-testing`: script steps `Interruption`, `InterruptionEnded`, `InputChanged`, `Silenced` and
  `DeviceLost`, which need no internal API, and `FakeAudioRecorder.emitChunk(..., track)`.
- Every enum new in 8.0.0 has SCREAMING_SNAKE_CASE entries (`Toggle.ON`, `InterruptionPolicy.STOP`), and the recorder
  and the live player share one `core.audio.DesktopAudioBackend`.
- `kmptoolkit-audio-recorder` (Android): `createAudioRecorder(context)` and `createAudioInputs(context)`: `AudioRecord`
  capture of the microphone and of other apps' playback (`AudioSources.deviceAudio(projection)`), processing,
  WAV, FLAC, AAC and Opus files, monitoring, and the library resampler when allowed. An overrun is reported
  as lost audio. A Bluetooth headset is waited for, for up to 4 seconds, before the recording opens; if it does not
  come up, `prepare` fails with `InputUnavailable`. Processing is read back `Off` only where the audio source cannot
  carry it and `Unknown` where a vendor may process by itself; echo cancellation and noise suppression are not refused
  when the device lists no effect. A device whose unprocessed source does not open records from the recognition source. The communication mode is held only while recording or playing needs it
  (the live player: while started). The end of an AAC or Opus file is waited for on a slow device, and the
  encoder used is the one the support answer found. The device list has microphones only and names
  where a built-in one sits. On API 24 to 28 a phone call interrupts a recording and nothing
  of it is recorded. A recording with echo cancellation or noise suppression holds the communication mode while it is
  started.
- `kmptoolkit-audio-recorder` (iOS): `createAudioRecorder()` and `createAudioInputs()`: capture on the shared engine,
  the app's own playback and a broadcast upload extension. `BroadcastAudioForwarder` puts app and microphone audio into
  the App Group for `AudioSources.broadcastExtension`; with `BroadcastOutputs` the extension also writes its own WAV
  and FLAC files, and `RecordingEvent.ExtensionFileFailed` says when it could not.
- `kmptoolkit-audio-recorder` (`jvm`): capture over Java Sound (JDK 21): stream, levels, processors, pause, device
  list, device loss, monitoring, WAV and FLAC files; processing, device audio and input choice by kind are answered as
  unsupported. With JDK 22+ the native hosts add: on macOS (CoreAudio) and Windows (WASAPI) processing, device audio,
  choice by kind, system AAC files and capture at the requested rate converted by the operating system; on Linux
  (PulseAudio or PipeWire) choice by kind and whole-system device audio. On macOS noise suppression and echo
  cancellation are one switch that gain control needs too: other combinations are answered `COMBINATION_NOT_OFFERED`.
- `kmptoolkit-audio-recorder`: a source that cannot deliver the requested channel count is converted by the library
  (many to one by averaging, one to many by copying); `ActualFormat.deviceChannelCount` names the source count.
  `ActualFormat.deviceSampleRate` names the hardware rate where it differs. Mixed sources are aligned by capture time
  and may arrive at different rates; a stall is told once as `LossCause.SOURCE_STALLED`. Monitoring starts with
  `start()`, stops while paused and returns on resume; `RecordingEvent.MonitoringStopped` says when it is lost.
- `kmptoolkit-audio-recorder`: `wav.WavCodec`, `wav.WavWriter`, `openWavWriter`, `WavResult` and `WavError`: PCM16,
  PCM24 and float WAV files whose header is exact after every write.
- `kmptoolkit-audio-recorder-testing`: the new `FakeAudioRecorder`, `createTestAudioRecorder` (the real recorder over a
  `ScriptedAudioInput`), `FakeAudioInputs` and `sineSamples`.
- `kmptoolkit-audio-player` (Android, iOS, `jvm`): `live.createLiveAudioPlayer` and `LiveAudioPlayer`, which plays PCM
  the app pushes as `Float`, `Short` or 16-bit PCM bytes: bounded queue, start threshold, underrun policy, drain and flush. An interruption pauses it and it
  never resumes by itself. On Android a
  `VoiceCommunication` player takes the audio focus only for a while, ducks when asked to and renders on an
  audio-priority thread.
- `kmptoolkit-audio-player-testing`: `FakeLiveAudioPlayer` and `ScriptedLiveOutput`.
- `kmptoolkit-files` (Android, iOS, `jvm`): `FileAccess.openWriter` returns a `FileWriter` for writing an existing file
  in place (`append`, `writeAt`, `sync`, `size`, `close`), with `UnexpectedSizeException` and `ClosedException`;
  `FileAccess.createWriter` creates a new file and keeps it open.
- `kmptoolkit-core` (internal, `@ToolkitInternalApi`, no compatibility promise): on iOS a coordinator of the
  process-wide `AVAudioSession`, a shared `AVAudioEngine` host and `AppAudioBus` (app-audio capture of what the
  `AVPlayer`s play); on Android the owners of the audio mode, communication device, call route and audio focus; on desktop `DesktopAudioHost`
  over Java Sound with native CoreAudio, WASAPI and PulseAudio hosts on JDK 22+. The artifact now exposes
  `kotlinx-coroutines-core` on iOS and `jvm`.

### Changed

- `kmptoolkit-audio-recorder`: `kmptoolkit-core` and `kmptoolkit-files` are now `api` dependencies.
- `kmptoolkit-audio-recorder`: `release()` returns before the files of an active recording are closed (call `stop()`
  first when the file is needed at once); a `prepare()` of the same explicit path waits for them, as it does while a
  `stop()` or a system end is still writing them.
- `kmptoolkit-audio-recorder`: `elapsed` leaves out the pre-roll, `level` also follows the input while waiting for
  sound, and a file that was deleted or replaced during the recording is reported `complete = false` with
  `FileError.NotFound`.
- Build: the internal `kmptoolkit.swiftshim` convention plugin compiles a module's Swift sources into a static archive per iOS target and embeds it in the klib through a cinterop. It runs on a Mac only; other hosts skip it and infer the iOS ABI dump.
- The Android artifacts depend on newer libraries, so these versions move up in your dependency graph:
  `androidx.biometric` 1.4.0 (was 1.2.0-alpha05), `androidx.core` 1.20.0, `androidx.activity` 1.13.1 and Media3 1.11.2.
  The minimum `compileSdk` and `minSdk` stay the same.
- `androidx.lifecycle` moves to 2.11.1, on Android and iOS.
- `kmptoolkit-biometric` (Android): the newer `androidx.biometric` changes what your app and its users see.
  - Your merged manifest gains `<applicationId>.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` (app-private, no prompt) and
    the `androidx.startup` provider with the `lifecycle` and `profileinstaller` initializers, and
    `ProfileInstallReceiver`.
  - `availability()` answers `Available` during a temporary lockout that used to read `UNKNOWN` (the prompt then reports
    the lockout), and `HARDWARE_UNAVAILABLE` where biometrics are disabled for apps; a prompt refused because of that or
    of the sensor privacy switch reports the same.
  - Stopping the activity with the prompt up cancels it only when the prompt is being removed for good.
  - `BIOMETRIC_OR_DEVICE_CREDENTIAL` asks for strong biometrics on older Android versions too, and the prompt shows the
    app icon.
- `kmptoolkit-video-player-javafx` is compiled against OpenJFX 27.0.1.1 (was 27.0.1). The app still supplies the runtime;
  27 or newer is supported.
- Build: Gradle 9.9.4, Android Gradle plugin 9.5.3 and, for tests, Robolectric 4.18.1.

### Fixed

- `kmptoolkit-biometric`: the fingerprint prompt on Android 9 and older works again, also in minified apps.
  `androidx.biometric` 1.2.0-alpha05 relied on a class of `androidx.core` that versions 1.18 and 1.19 emptied, and R8
  stripped its callbacks in an app compiled with `compileSdk` 37.
- `kmptoolkit-scheduler`: the platform notes said `SCHEDULE_EXACT_ALARM` is granted on install to apps targeting API
  33+; on Android 14+ it is denied by default for most new installs.
- `kmptoolkit-video-player-javafx` (and `kmptoolkit-audio-player-javafx`, which plays through the same engine): a speed set shortly after `play()`,
  a seek or a loop wrap is no longer lost when the player plays on but reports its time unevenly; the playback stayed
  at normal speed for good.
- `kmptoolkit-audio-player` (iOS): a seek back from a source that had just played to its end no longer lets the late
  report of that end complete the player with the playhead at the seek target, and a playing source goes on from there, after one seek or several.
- `kmptoolkit-video-player` (iOS): a seek away from the end of a source no longer lets the report of that end complete
  the player or, on a looping source, restart over the seek, and a playing source goes on from the target. A looping
  source sought onto its end while paused stays there and goes round at the next `play`.
- `kmptoolkit-video-player-javafx` (macOS): a speed other than 1 given by a resume or replay is no longer written to a native player that has already started because the FX application thread ran late, which could leave the player `Playing` with the playhead standing still; it is now given once the playhead has moved.
- `kmptoolkit-video-player-javafx` and `kmptoolkit-audio-player-javafx` (macOS): a second speed change soon after the last one on a playing player no longer leaves the player `Playing` with the playhead standing still; a speed changed again within 450 ms is now given once that time has passed and the playhead is moving.
- `kmptoolkit-audio-player` (iOS): the file player claims the audio session at `play`, not at `prepare`, so a file loads
  during a phone call. A refused session no longer fails the load; it leaves the player `Paused` and is reported through
  `playRefusalFlow`.
- `kmptoolkit-audio-player` (iOS): music of other apps stopped by a player, or by a recording followed by playback,
  is now told it may continue once the suite lets go of the session (`unload`, `release`, the end of the recording),
  whatever the order the holders are released in. The file player takes `resumeOtherApps` (default `true`); the live
  player does the same for `otherApps = null`. A `prepare` that replaces a source keeps the session. The recorder
  asks for it where it paused or ducked others, and its monitor does when it ran alone. In the background a player
  leaves the session active until the app returns, so a playlist that unloads between items keeps playing. The video
  player lets the session go only after its teardown.
- `kmptoolkit-video-player-compose`: a new `source` given while the previous one is still loading replaces that
  prepare instead of cancelling it, so on iOS the audio session is not let go in between.
- `kmptoolkit-video-player` (iOS): as the audio player, it claims the audio session at `play`, not at `prepare`, so a
  video loads during a phone call; music of other apps it stopped is told it may continue once the suite lets go of the
  session, also when the video player was the only holder. A looping source that is not playing is no longer set playing
  when its end is reported.
- `kmptoolkit-audio-recorder` (Android): a headset connecting or a route changing no longer runs system calls (device
  lists, the call mode, the communication device) on the main looper; the callbacks are heard on a thread of their own.
  This includes the built-in output routing of `kmptoolkit-core`, which the players use too.
- `kmptoolkit-core` (Android 12 and newer, used by `kmptoolkit-audio-recorder` and `kmptoolkit-audio-player`): the last
  release of the communication device no longer drops the choice the app made before the suite's first request. The
  device in force then is remembered and, at the last release, requested again when it was an external one (a
  headset, a wired, USB, Bluetooth or BLE device, a hearing aid), is still available and nobody routed elsewhere in
  the meantime; a built-in device or none is cleared as before, so the system keeps routing by itself.
  `kmptoolkit-audio-recorder`: the platform notes now say when the global speakerphone switch is written below Android
  12 (a recording with echo cancellation or noise suppression and a live voice-communication player, with no headset
  connected) and that a killed process leaves it as written.
- `kmptoolkit-audio-recorder`: a recording of microphone plus device audio dropped `RecordingRequest.playback` and
  `privacySensitive` before they reached the engines; the microphone engine now gets both (the device-audio engine
  neither, they concern the microphone).
- `kmptoolkit-storage` (Windows): a `put` is no longer starved by readers of the same process that reopen the store without a pause; the store's reads and writes pass a fair in-process gate (a read waits for a running write for at most 250 ms). Another process holding the file is still retried for about 2 s.
- `kmptoolkit-files` on a Windows JVM: the retry of a rename that Windows refuses with access-denied now lasts about 2 s (47 tries, 1 to 50 ms apart) instead of about 210 ms, so a reader that reopens the file without a pause no longer makes `writeAtomically` fail with `AccessDenied`.
- `kmptoolkit-video-player-vlcj`: frames are the size of the picture; the decoder's alignment padding (rows of garbage
  under the picture, seen with libVLC 3 on Windows) is no longer part of them.
- `kmptoolkit-video-player-vlcj` and `kmptoolkit-video-player-javafx` on Windows: a file the user may not read fails the
  load with `FileNotFoundException`, as elsewhere, instead of being handed to the player (`File.canRead()` does not
  look at access control lists).
- `kmptoolkit-video-player-javafx`: on Windows a video that had played to its end did not stay paused after a
  `seekTo()`, and could ignore every later `play()` and `seekTo()`. OpenJFX breaks a player that is paused there, so
  the engine now pauses it at the first seek instead.
- `kmptoolkit-video-player-javafx` (and so `kmptoolkit-audio-player-javafx` over video): on Windows a load of a good
  H.264 file failed at random with `MediaException` `ERROR_MEDIA_INVALID` (the OS decoder gives no picture for a whole
  stream now and then). The engine now builds the player again for up to 3 seconds before it reports that error, so
  a file that really is corrupt reports it up to 3 seconds later on Windows; no API change, macOS and Linux unchanged.
- `kmptoolkit-video-player-javafx` on macOS: a `play()` at a speed other than 1 that came 100 ms or more after a seek (a
  speed set, `seekTo()`, then `play()`; or a seek on a paused player and a `play()` later) could leave the picture standing
  at the seek target for good, in about a third of the runs. The speed is now given 300 ms after such a play instead of
  at once, still before the picture starts to move; no API change.
- `kmptoolkit-video-player-javafx` on Windows: releasing a player, or giving up a load, on a network source whose body had
  stopped arriving held the whole JavaFX toolkit thread (the application's UI) until the connection ended, 22 seconds in
  the test; the player is now freed on a thread of its own. No API change.
- `kmptoolkit-video-player-javafx` on Windows: a `File` whose name is in decomposed Unicode form (an accent stored as a second code point, as macOS file systems and zips made there give it) failed with `MEDIA_UNAVAILABLE`, because the URI built for it named the composed name, another file on NTFS. The URI now keeps the name as written. No API change.
- `kmptoolkit-video-player-javafx` on Windows: a load of a source that cannot be opened (a refused connection) failed now and
  then, about one load in twenty, with the player's generic `MediaException` of type `UNKNOWN` ("Could not create player!")
  instead of the media's specific `MEDIA_INACCESSIBLE`, because OpenJFX reports the two in no fixed order and the first was
  kept. The generic one now waits 300 ms for the specific one. No API change.
- `kmptoolkit-video-player-javafx` on macOS: a speed given right after a second `play()` of a player that was already playing was
  written within the first milliseconds of that play, the window in which a rate change can leave the playhead standing still
  (found by the FX-thread sequence fuzz, seed 1004). That play is now treated like any other: the speed waits for the playhead
  to move. No API change.
- `kmptoolkit-files` on a Windows JVM: a rename onto a directory or an open of a directory is `IsADirectory` or
  `DirectoryNotEmpty` (was `AccessDenied`); a path below a regular file is `NotADirectory` (was `NotFound`, `Io` or an
  empty listing); `move` of a directory onto a file is `NotADirectory` (it used to replace the file); replacing a
  symbolic link to a directory is `Unsupported` (was `AccessDenied`).
- `kmptoolkit-files` on a Windows JVM: within one process, `delete`, no-replace `move`, stats and listings no longer
  fail or lose a name because of a concurrent read, replace or removal of the same path.
- `kmptoolkit-files` on a Windows JVM: a read or a rename interrupted while it waits for another call of the library
  answers `Io` with a `ClosedByInterruptException` cause, as on other platforms (was `AccessDenied`).
- `kmptoolkit-storage` on a Windows JVM: a read of the plain store interrupted while it waits to retry a refused open
  answers `OperationFailed` with a `ClosedByInterruptException` cause and keeps the thread's interrupt status, instead
  of throwing `InterruptedException`.
- `kmptoolkit-downloader`, unit tests on a Windows host only (devices are unaffected): an archive entry that the host
  file system would not keep under its own name (a backslash, a trailing dot or space, a drive letter, a name over 255
  units) fails the commit with `ResourceIntegrityException` instead of landing elsewhere or failing as a storage error.
- `kmptoolkit-video-player-vlcj` on Windows: an asset path with a backslash is a missing asset, as on other hosts (a
  class-path directory used to resolve it).
- `kmptoolkit-video-player` on Android: a `load`/`prepare` cancelled after its source became ready no longer leaves
  it loaded; `release`, `unload` and `prepare` from a background thread wait for an event being delivered on the main
  thread, so it cannot reach the next source; a seek or `stop()` from a background thread made as the source reached its
  end wins over that end.
- `kmptoolkit-video-player` on iOS: a cancelled `load`/`prepare` or a `release` made from a background thread while the
  load was on its way to the main thread no longer leaves a source loaded; `release` from a background thread waits for
  an event being delivered on the main thread.
- `kmptoolkit-files`: `createAppDirectories` on the desktop JVM judges and joins paths by the syntax its `FileAccess`
  reads, so it works with the POSIX `FakeFileAccess` of `kmptoolkit-files-testing` on a Windows host.
- Desktop video engines (and the audio players over them): a seek or `stop()` made as the source reached its end wins
  over that end (`kmptoolkit-video-player-vlcj`, `-javafx`).
- `kmptoolkit-video-player-vlcj`: a seek made as a looping source wraps is applied after the restart; overlapping libvlc
  callbacks report one buffering or size change once and in order; a cancelled load no longer waits for the creation of
  the libvlc instance, and `release`/dispose never wait for it.
- `kmptoolkit-video-player-javafx`: a seek made as a looping clip wraps no longer holds the speed back until the next
  wrap; a JavaFX toolkit that fails with an `AssertionError` or `InternalError` is reported as not available.
- `kmptoolkit-storage` (desktop): on Windows a store whose name cannot be a file name (`a:b`, `CON`) answers with a
  typed failure instead of throwing, and a read that meets a concurrent write or clear is retried instead of
  failing with "access denied".

## [7.0.0] - 2026-12-01

Source and binary breaking for `kmptoolkit-audio-player` and `kmptoolkit-audio-player-testing`, for implementers of `VideoPlayer` or `VideoControlsScope`, and for `kmptoolkit-downloader` (`DownloaderRegistry.current`). The audio player gains the desktop (`jvm`) target and two opt-in desktop engines, and is brought level with the video player. Migration recipe: [`docs/kmptoolkit-audio-player/07-migrating-to-7.md`](docs/kmptoolkit-audio-player/07-migrating-to-7.md).

### Breaking

- `kmptoolkit-audio-player`: `AudioPlayer` gains the abstract members `playbackSpeedFlow`, `playbackSpeedRange`, `volumeFlow`, `isMutedFlow`, `repeatModeFlow`, `isBufferingFlow`, `setVolume`, `setMuted` and `setRepeatMode`, and is `@SubclassOptInRequired(ToolkitInheritanceApi::class)`. A hand-written implementation opts in and implements them; a test double should become `createAudioPlayer(FakePlaybackEngine())`.
- `kmptoolkit-audio-player`: `playbackSpeed` is deprecated (WARNING) in favour of `playbackSpeedFlow`. Its default body is `playbackSpeedFlow.value`, so an implementation that overrode `playbackSpeed` should delete the override.
- `kmptoolkit-audio-player`: `PlaybackEngine` gains the abstract `setVolume(Float)` and `setLooping(Boolean)`, plus `supportedSpeedRange` (default: any rate) and `dispose()` (default: no-op). `PlaybackEngineListener` gains the abstract `onBufferingChanged(Boolean)`. An engine whose `supportedSpeedRange` has a `NaN` or negative bound, an infinite lower bound, no positive rate (`0f..0f`) or no rate at all now makes `createAudioPlayer` throw `IllegalArgumentException`.
- `kmptoolkit-audio-player`: the written engine contract changes: threading (any thread, never two calls at once; the listener may be called from any thread and while the engine holds a lock), the bounded unwind of a cancelled `load`, and the rule that a method that throws no longer wedges the player. `seekTo` now receives at most `Long.MAX_VALUE / 1_000_000`, and a stale completion is followed by `start()` while the player is playing.
- `kmptoolkit-audio-player`: `AudioSource.Asset`, `File` and `Remote`, and `AudioPlayerConfig`, are plain classes. `copy` and `componentN` are gone; `equals`, `hashCode` and `toString` are kept. `AudioPlayerConfig` gains `loadTimeout` as its last parameter (default 30 s), so the old three-argument constructor signature is gone for precompiled callers; Swift callers of its initializer pass the new argument, and a Java caller can use only the no-argument constructor (`loadTimeout` is a `kotlin.time.Duration`, a value class).
- `kmptoolkit-audio-player`: `prepare` ends in `Error(AudioPlayerLoadTimeoutException)` after `AudioPlayerConfig.loadTimeout` (30 s) on every platform. It used to wait without bound on Android and iOS. `Duration.INFINITE` restores that.
- `kmptoolkit-audio-player`: a `prepare` after an earlier one (loaded, completed or failed) now frees the engine's source first through `PlaybackEngine.release()`, unless an `unload`, a cancellation or a timeout already freed it, as the video player does; what the replaced source's engine reports afterwards is dropped. A consumer test that does `prepare(a); prepare(b); release()` and asserts `FakePlaybackEngine.releaseCount == 1` now sees `2`.
- `kmptoolkit-audio-player`: a completion reported before a seek away from the end is dropped, so a player that was `Playing` keeps playing from the seek target instead of ending `Completed`.
- `kmptoolkit-audio-player`: `release()` and `unload()` rethrow an exception thrown by the engine, after the player has settled on `Idle` (and been disposed).
- `kmptoolkit-audio-player`: the dependency on `kmptoolkit-core` is now `api`, because `AudioPlayer` carries `@SubclassOptInRequired(ToolkitInheritanceApi::class)`.
- `kmptoolkit-audio-player-testing`: the `FakePlaybackEngine` constructor gains `supportedSpeedRange` (a binary break for precompiled callers), and `completePlayback()` while looping rewinds without reporting a completion.
- `kmptoolkit-video-player`, `kmptoolkit-video-player-compose`: `ToolkitInheritanceApi` moved from `io.github.jamal_wia.kmptoolkit.video.player` to `io.github.jamal_wia.kmptoolkit.core` (`kmptoolkit-core`). A consumer that opted in to implement `VideoPlayer` or `VideoControlsScope` changes one import; nothing else changes. `kmptoolkit-video-player` already exposes core as `api`, so no build change is needed.
- `kmptoolkit-downloader`: `DownloaderRegistry.current` is now a plain `Downloader?` (a peek, like `UploaderEngineRegistry.current`), no longer a `StateFlow<Downloader?>`. A `StateFlow` conflates by `equals`, so it could not publish a registration that is `equals()` to the previous one, and a hand-written `StateFlow` would break the conflation that `distinctUntilChanged` relies on. Replace `current.value` with `current`; to wait for a registration, use `await()`.

### Added

- `kmptoolkit-audio-player`, `kmptoolkit-audio-player-testing`: the `jvm` target, so a shared module that takes an `AudioPlayer` compiles for desktop.
- New artifacts `kmptoolkit-audio-player-javafx` (`createJavaFxAudioPlayer`, `isJavaFxAudioPlayerAvailable`, `JavaFxAudioPlayerException`) and `kmptoolkit-audio-player-vlcj` (`createVlcjAudioPlayer`, `isVlcAudioPlayerAvailable`, `VlcAudioPlayerException`): JVM-only desktop engines, each a thin adapter over the matching desktop video engine. OpenJFX is GPL-2 + Classpath Exception (JDK 25); vlcj is GPL-3 (JDK 21, a VLC 3.x matching the JVM's architecture).
- The internal artifact `kmptoolkit-audio-player-video-bridge` (JVM-only), reached only through the two engine artifacts; every public symbol is `@ToolkitInternalApi`.
- `kmptoolkit-audio-player`: `RepeatMode`, `AudioPlayerLoadTimeoutException`, `AudioPlayerConfig.loadTimeout`, and on `AudioPlayer` the volume, mute, repeat, buffering and speed flows with `playbackSpeedRange`.
- `kmptoolkit-audio-player-testing`: `FakePlaybackEngine.appliedVolume`, `isLooping`, `disposeCount`, `setBuffering` and the `supportedSpeedRange` parameter.
- `kmptoolkit-core`: the public opt-in marker `ToolkitInheritanceApi`, which also covers `AudioPlayer`.
- `kmptoolkit-video-player-javafx` and `kmptoolkit-video-player-vlcj`: the internal factories `createJavaFxVideoEngine` and `createVlcjVideoEngine` (`@ToolkitInternalApi`, not for consumers).
- Build: the non-published `smoke-audio-desktop` module and its task `:smoke-audio-desktop:smokeAudioDesktop`, a JVM smoke of the desktop audio engines (project dependencies, or the released coordinates with `-PusePublishedArtifacts`; `-Pkmptoolkit.smoke.required=true` turns a skipped engine into a failure). `RELEASING.md` gains "Desktop audio checks" and "Audio playback on a device".
- Build: `checkSyncHygiene`, registered by every module (and by the `smoke-*`, `sample`, `docs-samples` and `storage-ios-harness` hosts), keeps new `@Volatile`, read-modify-write on shared state cells (also across files) and undocumented low-level primitives out, ratcheted by `build-logic/sync-hygiene-baseline.txt`. See `CONTRIBUTING.md`, "Synchronisation in production and test code".

### Deprecated

- `kmptoolkit-audio-player`: `AudioPlayer.playbackSpeed`. Observe `playbackSpeedFlow`.

### Changed

- `kmptoolkit-audio-player`: `PlayerState.Preparing` no longer claims to cover buffering; a stall is `isBufferingFlow`.
- Internal, no API change: shared mutable fields across the suite are now coroutine state cells (`MutableStateFlow`) instead of `@Volatile` fields, including the Media3, AVPlayer, JavaFX and VLCJ video engines, the desktop storage internals and the test fakes.
- `kmptoolkit-audio-player`: on iOS `seekTo` is frame-accurate (zero tolerance instead of the nearest sync point), and a failure message carries the underlying `NSError` domain and code.
- `kmptoolkit-audio-player`: docs: the iOS interruption behaviour is corrected (the system pauses session playback while the state may still read `Playing`; the app observes `AVAudioSession.interruptionNotification`), and the new desktop sections are added.

### Fixed

- `kmptoolkit-audio-player`: a seek (`seekTo`, `seekForward`, `seekBackward`) of a source whose platform reports no length now publishes the position the engine reports after the seek, so a skip past the real end of a paused, ready or playing player shows where the engine clamped to (or stayed, when it ignores the seek) instead of the requested target.
- `kmptoolkit-flashlight`: `stop()` and a running blink loop no longer throw or crash when the system refuses a torch switch with any exception (on Android a `SecurityException` when the app may not use the camera right now); the refusal is a lost cue, the loop keeps asking each cycle, and `stop()` still cancels it.
- `kmptoolkit-flashlight` (Android): `createFlashlight` no longer throws when a listed camera vanished before its characteristics were read or the camera service refuses to list or describe cameras: such a camera is skipped, and the flashlight is unavailable only when no camera has a flash.
- `kmptoolkit-permission` (Android): a request that waits for the user to come back from a system screen now removes its resume listener on every way out even when the `ActivitySubscription` handed out by a custom `ActivityAccess` has an `equals` or `hashCode` that throws; the handle is no longer compared.
- `kmptoolkit-audio-player-javafx`, `kmptoolkit-audio-player-vlcj`: a `load` that is refused or fails or is cancelled before it reaches the video engine (a blank asset path, a failing or cancelled asset lookup) now discards the source loaded before, and a listener whose install threw from the video engine stays silent even when the engine stored it first.
- `kmptoolkit-audio-player-javafx`: an asset load asks the class loader about a name once, in a lookup that can be abandoned. A class loader that stalled on the second question used to hold a cancelled or timed-out load, and a thread of `Dispatchers.IO`, until it returned.
- `kmptoolkit-audio-player-javafx`, `kmptoolkit-audio-player-vlcj`: a `load` that fails or is cancelled inside the video engine, for instance on a missing asset or file, no longer keeps the source loaded before it.
- `kmptoolkit-audio-player`: `release()` during a `load` no longer detaches the engine listener while that `load` is still running; the detach waits for it with the rest of the teardown.
- `kmptoolkit-audio-player`: an engine call that throws no longer breaks the player's lock or leaves `release()` half done.
- `kmptoolkit-audio-player` (iOS): `release()` during an iOS `load` now ends that `load` at once with an `IllegalStateException`, also while the main thread is busy and also when it lands after the load's main-thread work finished but before the caller resumed; `load` no longer returns normally for a source `release()` already freed.
- `kmptoolkit-audio-player` (iOS): an asset path without a file name or without an extension (`".mp3"`, `"chime.mp3."`) is refused with an `IllegalArgumentException` instead of loading some other resource of the bundle.
- `kmptoolkit-audio-player` (iOS): a `load` released or cancelled before the main thread starts its work no longer switches and activates the audio session.
- `kmptoolkit-audio-player` (iOS): a looping source whose end meets a `seekTo` to or past the end now applies the seek first: a paused source stays at the target instead of reporting position 0 and then jumping to the end, and a playing one restarts after it.
- `kmptoolkit-audio-player` (iOS): a paused looping source that was seeked to or past the end no longer jumps back to position 0 when `AVPlayer` posts the end of that seek after the seek, or a later seek away from the end, has completed; it stays where the latest seek put it, and a `play()` at the end goes round even when `AVPlayer` posts no further end. A position read from the item's clock is no longer past a known length (it could read a millisecond beyond the end).
- `kmptoolkit-audio-player` (iOS): an end-of-item notification already queued on the main thread when another thread calls `seekTo` away from the end is no longer reported (the player used to end `Completed` after the seek), and a looping restart queued before such a seek no longer replaces the accepted playhead. A seek to or past the end still completes.
- `kmptoolkit-audio-player`: a late report of a dropped source (a completion, a failure or a stall) can no longer complete, fail or stall the source that replaced it, including a report made from inside the release that a new `prepare` triggers.
- `kmptoolkit-audio-player`: a completion that raced a seek, stop or rewind no longer ends or stops playback.
- `kmptoolkit-audio-player`: `PlaybackEngine.dispose()` is called once, last, from `release()`, after a deferred release too.
- `kmptoolkit-audio-player`: a collector on an immediate dispatcher that calls the player from inside a flow write (a pause during a seek, a play during `stop()`, a rewind during a completion, an `unload()` or `release()` while a `prepare` begins or settles, a repeat mode answered from inside `setRepeatMode`) no longer has its call undone: `stateFlow` agrees with the engine and the position flow afterwards, and a released or unloaded player is `Idle`, not `Preparing` or `Ready` over a freed engine.
- `kmptoolkit-audio-player`: an engine call that throws after the engine was already driven (a position or length read inside `play()`, `pause()` or `stop()`, the seek `stop()` makes after pausing, the speed `play()` or `replay()` sets after starting) settles the player on `Error` (the caller still gets the exception) instead of leaving a state that disagrees with the engine.
- `kmptoolkit-audio-player`: a blank file path ends in `Error(IllegalArgumentException)` even when the engine's `release()` throws (the release failure is attached as suppressed).
- `kmptoolkit-audio-player`: every `prepare` is bounded by the load timeout, so a load the platform never finishes (one that still honours cancellation) ends in `Error(AudioPlayerLoadTimeoutException)` instead of waiting for ever.
- `kmptoolkit-audio-player`: iOS reports a playback failure after load (failed to play to the end, a late item failure).
- `kmptoolkit-audio-player`: stalls are reported through `isBufferingFlow` on Android, iOS and desktop.
- `kmptoolkit-audio-player`: iOS touches `AVPlayer` only on the main thread, and `release()` never blocks.
- `kmptoolkit-audio-player`: the Android engine publishes its listener safely across threads, and never calls it after `release()` returns.
- `kmptoolkit-audio-player`: on Android a stall that begins while the source is still preparing is no longer lost (`isBufferingFlow` is `true` from `Ready` on if it has not ended); a load cancelled while `MediaPlayer` is blocked in `setDataSource` returns at once (the orphaned handle is released when the platform call returns), so `loadTimeout` bounds the open phase too; `release()` ends a load that waits for the platform to prepare.
- `kmptoolkit-audio-player`: on Android `release()` never blocks, as on iOS: the native `MediaPlayer.release()` runs on an engine thread, so `unload()`, `release()`, a `prepare` that replaces a source, and a cancelled or timed-out load no longer wait for a platform teardown that blocks.
- `kmptoolkit-audio-player` (Android): the engine frees a released `MediaPlayer` exactly once even when its IO dispatcher takes the free task and then fails, a listener setter throws an `Error` or the platform a runtime exception while `release()` detaches or frees it, or the dispatcher refuses the task (the error of a failing load is not replaced); a `load` whose open task the dispatcher refuses ends with a failure instead of waiting for ever (and no longer reports an uncaught exception).
- `kmptoolkit-audio-player` (Android): a `release()` that lands at any point of a load before it returns, also just before it starts waiting for the platform or right after the platform reported prepared, ends that load with a `CancellationException`: `load` no longer hangs, returns normally for a source `release()` freed, or calls `prepareAsync()` on the freed handle and ends with the platform's `IllegalStateException`; a load whose open task could not free its handle because the native free died with an `Error` no longer waits for ever; a dispatcher that throws instead of taking an engine task no longer leaves a coroutine active for ever in the engine's scope.
- `kmptoolkit-audio-player` (Android): an end of the source that the platform raised before a `seekTo` away from the end, and delivered after it, no longer completes the player over the seek: it is dropped, and a playing source goes on from the seek target at the chosen speed.
- `kmptoolkit-audio-player` (Android): a `load` cancelled after the platform reported prepared, while the settings or listeners are being applied, ends with the cancellation and leaves nothing loaded.
- `kmptoolkit-audio-player` (Android): an IO dispatcher that throws from `isDispatchNeeded` no longer leaves one unfinished coroutine behind per task of the engine.
- `kmptoolkit-audio-player` (Android): a `load` that is already cancelled, or is cancelled or released while its open still waits for a free thread, creates no `MediaPlayer` and opens nothing; a `load` that fails because the platform refuses a setter applied after preparation (a listener setter, for instance) releases its `MediaPlayer`.
- `kmptoolkit-audio-player` (Android): opens blocked in the platform no longer stall the next load or the app's other `Dispatchers.IO` work: opening and freeing run on threads of the engine's own (up to 512 blocked at once).
- `kmptoolkit-audio-player` (Android): the latest `setVolume` and looping request wins over a value a concurrent load was applying, a refused volume no longer keeps looping from being applied, and a second platform error of an already failing load is not reported to the listener.
- `kmptoolkit-audio-player`: on iOS a `release()` or `unload()` during a load ends it at once, a looping source restarts at the chosen speed without reporting a completion, and a paused looping source stays paused at its end.
- `kmptoolkit-audio-player` (Android, iOS): the engine's `setListener` replaces the previous listener also when the new one is `equals()` to it.
- `kmptoolkit-audio-player` (iOS): cancelling a `load` (the load timeout included) returns at once even while the main thread is busy, and a load cancelled just after the platform finished loading leaves nothing loaded.
- `kmptoolkit-audio-player` (iOS): no completion is reported for a source that is still loading, and a failure that arrives just before `load` returns is thrown by `load` instead of reported to the listener.
- `kmptoolkit-audio-player` (iOS): releasing or abandoning a load detaches the item from its `AVPlayer` and cancels the asset's loading, so the player of a stalled stream is not kept alive until the connection attempt ends.
- `kmptoolkit-audio-player`: `AudioPlayer`'s lifecycle KDoc no longer calls the settings calls no-ops after `release()`. As the player always did, and as `VideoPlayer` documents, `setPlaybackSpeed`, `setVolume`, `setMuted` and `setRepeatMode` still record their value in their flow after `release()` and never reach the engine; the transport calls are the no-ops.
- `kmptoolkit-audio-player`: the restart of a looping source under `RepeatMode.One` (a completion the platform posted just as the mode changed) asserts the chosen speed again, so an engine whose `start()` resets the rate no longer plays the restarted source at normal speed while `playbackSpeedFlow` reports the chosen one.
- `kmptoolkit-audio-player`: a poll tick publishes `playbackPositionFlow` before the `Playing` state that carries the position, and `play()` publishes the position it read in both flows (also after a seek the platform landed elsewhere than requested), so a collector that reads one flow when the other changes finds them agreeing.
- `kmptoolkit-audio-player`: a relative skip past the real end of a source of unknown length now completes (`Completed` where it ended) instead of dropping the engine's completion as stale and leaving the player `Playing` at the end.
- `kmptoolkit-audio-player`: a `prepare` whose caller is already cancelled when it is called, over a playing source, leaves a clean `Idle` (playhead `0`, no position poll left running) instead of `Idle` with the old playhead and a poll that kept ticking.
- `kmptoolkit-audio-player`: with no known length, an end reported while a seek moved the playhead back (`seekBackward`, an absolute seek, `replay()`) is no longer turned into a completion.
- `kmptoolkit-audio-player`: a `prepare` cancelled while `release()` was racing it no longer calls the engine after it was disposed.
- `kmptoolkit-audio-player`: a player call an engine makes from inside one of its own methods (a forwarded app callback, an error handler that releases the player) runs right after the player call that was driving the engine, like the engine's own event reports; it can no longer be undone or leave the player half-transitioned, and after `release()` the engine is never called again.
- `kmptoolkit-audio-player`: many `prepare` callers cancelled while waiting behind one slowly unwinding load no longer overflow the stack and leave the next `prepare` waiting for ever.
- `kmptoolkit-audio-player`: a long-lived player no longer keeps the coroutine of a cancelled `prepare` caller, and its context, reachable until the next `prepare` or `unload`.
- `kmptoolkit-audio-player-javafx`, `kmptoolkit-audio-player-vlcj`: a `CancellationException` that the video engine throws from a load on its own, while the player still wants the load, ends in `Error` with no video type anywhere in its cause chain, like every other failure. It used to reach the consumer unmapped.
- `kmptoolkit-audio-player-javafx`, `kmptoolkit-audio-player-vlcj`: the player never shows a negative length or position when the video engine reports `-1` for an unknown one; it shows `0`.
- `kmptoolkit-audio-player-javafx`, `kmptoolkit-audio-player-vlcj`: a listener that was replaced or detached stays silent even when the video engine threw from the install.
- `kmptoolkit-audio-player-javafx`, `kmptoolkit-audio-player-vlcj`: `isJavaFxAudioPlayerAvailable()` and `isVlcAudioPlayerAvailable()` answer `false`, and do not throw, when the runtime fails with an `Error` of its own; only `OutOfMemoryError` and `StackOverflowError` still propagate.
- `kmptoolkit-audio-player-javafx`, `kmptoolkit-audio-player-vlcj`: overlapping listener installs leave the listener of the last call in place, without dropping an event reported while it is installed.
- `kmptoolkit-audio-player-javafx`, `kmptoolkit-audio-player-vlcj`: a blank asset path (empty, only `/`, or whitespace) ends in `IllegalArgumentException` on both engines, without asking the class loader.
- `kmptoolkit-audio-player-javafx`, `kmptoolkit-audio-player-vlcj`: cancellation and `loadTimeout` end an asset lookup at once even when the class loader ignores interrupts, and, on VLCJ, the copy of a jar asset too. Abandoned work is bounded (16 threads per engine, 64 per process, separately for lookups and VLCJ's copies) and does not use up `Dispatchers.IO`'s own limit; past the bound further loads wait until a thread frees, they are cancelled or they time out, and a cancelled waiting load keeps nothing in memory.
- `kmptoolkit-video-player-vlcj`: cancelling a load, or replacing it with `prepare`, `unload` or `release`, returns at once while libvlc is being discovered or an asset in a jar (or behind another non-file class loader) is still being copied from a slow stream; the work finishes in the background and the temporary copy is deleted. Abandoned work is bounded (16 threads per engine, 64 per process) and a cancelled load waiting for a thread keeps nothing in memory. The copy part of this was present since 6.0.0.
- `kmptoolkit-video-player` (iOS): a `VideoSource.Asset` path whose file name has no name or no extension (such as `.mp4` or `clip.mp4.`) no longer plays another bundled video; it fails with `IllegalArgumentException`, as on `kmptoolkit-audio-player`.
- `kmptoolkit-audio-recorder`: the Android and iOS recorder engines release their platform recorder once even when two releases race.
- `kmptoolkit-downloader`: `DownloaderRegistry.register` replaces the registered downloader also when the new one is `equals()` to it.
- `kmptoolkit-uploader`: `UploaderEngineRegistry.register` replaces the registered engine also when the new one is `equals()` to it; `unregister` compares by identity as documented (it used `compareAndSet`, which compares by `equals`); an engine whose `equals` throws no longer breaks register, unregister or await.
- `kmptoolkit-files-testing`, `kmptoolkit-language`: `FakeFileAccess.beforeOperation` and `LocalizedApplicationResources.readLanguageFrom` again take the most recent value when it is `equals()` to the previous one (a regression of the internal state-cell change in this release).
- `kmptoolkit-video-player-vlcj`, `kmptoolkit-audio-player-vlcj`: a seek made while earlier work waits on VLCJ's task thread (for example right after `play()`) is the reported playhead at once, so a `seekForward()` right after it steps from its target; an older seek still pending before output began was reported instead.
- `kmptoolkit-video-player-javafx`, `kmptoolkit-audio-player-javafx`: a playback speed set at the moment a looping clip wraps is held back like any speed given right after a seek; it was written right next to JavaFX's restart of the clip, which on macOS can leave the playhead standing still for good.
- `kmptoolkit-video-player-javafx`, `kmptoolkit-audio-player-javafx`: a `pause()` and `play()` made at the moment a looping clip wraps resume without a seek of the engine's own and wait out the gap after a speed set while paused. They used to seek on the restart JavaFX had just made, which on macOS can leave the playhead standing still for good.
- `kmptoolkit-video-player-javafx`, `kmptoolkit-audio-player-javafx`: a resume at a speed other than 1 after a pause, on a clip that was seeked while it played, now gives the speed once the playhead has moved, as any other resume does. It used to give it right after `play()`, which on macOS often left the clip `Playing` with its playhead standing still.
- `kmptoolkit-files` (Android, iOS): `AppDirectories.directory` returns `FileError.Io` (with a `null` path) instead of throwing when the platform names no directory for a root; `rootPath` throws a documented `IllegalStateException` for it.
- `kmptoolkit-audio-recorder` (Android): a framework that lacks or refuses a silence-detection or level-reading method no longer makes `prepare()`, `release()`, the level meter or the platform's recording-configuration callback throw, and `release()` frees the microphone.
- `kmptoolkit-systembars` (Android): a window that refuses the keep-screen-on write no longer stops the flag from being set or cleared on the other windows, nothing is thrown, and a refused release is repeated when that window resumes.
- `kmptoolkit-systembars`: `setKeepScreenOn` called from inside the controller's own window write (Android) or idle-timer write (iOS) wins as the last call, and a controller released from inside another's write no longer clears a window that one holds.
- `kmptoolkit-systembars` (Android below API 30): a system-bars change made from inside a window write is no longer partly overwritten by the change that was being applied.

### Known issues

- `kmptoolkit-video-player-javafx`, `kmptoolkit-audio-player-javafx`: the first toolkit start, file checks on a hung file system and the media probe of a load are not ended by cancellation or the load timeout.
- `kmptoolkit-video-player-vlcj`, `kmptoolkit-audio-player-vlcj`: creating the libvlc instance (the first load of an engine) is not ended by cancellation or the load timeout.

## [6.0.0] - 2026-11-18

### Breaking

- `kmptoolkit-location`: the API is replaced as a whole; see [`docs/kmptoolkit-location/07-migrating-to-6.md`](docs/kmptoolkit-location/07-migrating-to-6.md).
  - `LocationProvider.getCurrentLocation()` and `observeLocation()` return `LocationReading` (a `LocationFix` with its accuracy and the platform's facts, or a typed `LocationUnavailability` reason: `PERMISSION_MISSING`, `SERVICE_DISABLED`, `NO_FIX`, `UNSUPPORTED`) instead of `GeoCoordinates?`, and take per-call `CurrentLocationOptions` / `LocationUpdatesOptions`. A `null` of 4.x could mean any of the four reasons.
  - `LocationProviderConfig` is removed. `createLocationProvider(context, config, logger)` and `createLocationProviderWithLauncher(context, launcher, config, logger)` lose the `config` parameter on Android; `createLocationProvider(config, logger)` becomes `createLocationProvider(logger)` on iOS. The old `singleFixTimeoutMillis` is the `timeout` of the call.
  - `LocationProvider` gains `observeLocationEnabled()`; custom implementations (decorators) must implement it.
  - `GeoCoordinates` validates: its constructor (and `copy`) throws `IllegalArgumentException` for a non-finite or out-of-range value. This is a runtime throw the compiler cannot show. Build coordinates from stored or remote data with `GeoCoordinates.orNull`.
  - The stream ends the same way on every platform: after `Unavailable(PERMISSION_MISSING)` or `Unavailable(UNSUPPORTED)` it completes; it stays open through `SERVICE_DISABLED` and `NO_FIX`. A missing permission no longer emits `null` on Android.
  - Android no longer returns a cached fix of any age: the default maximum age is 30 s (`Duration.INFINITE` restores "any"), judged on `elapsedRealtimeNanos` so a wall-clock correction does not change it.
  - Android: the default accuracy is now `BALANCED` (4.x asked for the most accurate provider); pass `accuracy = LocationAccuracy.HIGH_ACCURACY` to keep GNSS-grade fixes.
  - iOS no longer turns `kCLErrorLocationUnknown` into a value, and answers `PERMISSION_MISSING` at once when authorization is missing instead of waiting out the timeout.
  - iOS: `observeLocation()` no longer lets CoreLocation pause updates automatically. 5.x never set the property, so the stream ran with Apple's default (`true`); an app that relied on the system pausing a stationary stream now keeps location updates running, with no compile error. Opt back in with `IosLocationUpdatesOptions(pausesLocationUpdatesAutomatically = true)`, which also reports the pause as `Unavailable(NO_FIX)`.
  - `observeLocation()` applies `minUpdateInterval` and `minUpdateDistanceMeters` as a trailing-edge throttle on every platform (iOS used to ignore the interval): the newest fix that arrives early is delivered when the interval ends unless a fix that is too close discards it, and a reading with a reason is never delayed, discards a waiting fix and resets the reference. A cached first fix (the seed) and every reseed after the service came back do not start the interval.
  - `kmptoolkit-logging` is no longer an `api` dependency of location's `commonMain`, only of `androidMain` and `iosMain`. Shared code that used `Logger` only through location must depend on `kmptoolkit-logging` directly.
- `kmptoolkit-location-testing`: `FakeLocationProvider` is rewritten: constructor `(locationEnabled, streamSeed)`, `emit(LocationReading)`, `currentLocationAnswer` (default `Unavailable(NO_FIX)`; `emit` no longer changes what `getCurrentLocation` answers), `holdCurrentLocation()` / `releaseCurrentLocation(reading)` / `pendingCurrentLocationCalls`, and the recorders `currentLocationCalls`, `activeUpdatesOptions` and `activeObservers`. The 4.x constructor `FakeLocationProvider(current: GeoCoordinates?, ...)` and `emit(GeoCoordinates?)` are removed. The fake is thread safe and its stream ends like the real providers' (`PERMISSION_MISSING` and `UNSUPPORTED` complete the collectors, also when a later `emit` follows at once).
- `kmptoolkit-permission`: `IosPermissionOptions` gains `temporaryFullAccuracyPurposeKey` (last parameter, default `null`). This is source-compatible for Kotlin callers and binary-incompatible for precompiled callers of its constructor and `copy`: the `<init>(Set<IosNotificationOption>)` and `copy(Set<IosNotificationOption>)` signatures are gone. Swift callers of the initializer must pass the new argument, because Kotlin default arguments are not exported to Swift.
- `kmptoolkit-storage`: the encrypted-store API, and the typed errors of every store, change; see [`docs/kmptoolkit-storage/07-migrating-to-6.md`](docs/kmptoolkit-storage/07-migrating-to-6.md).
  - `SecureKeyValueStorage` now extends the new `EncryptedKeyValueStorage`, which adds `protection` and `suspend fun ensureKey()`. Every implementation (a decorator, a hand-written fake) must provide them; Kotlin `by` delegation provides them automatically. A plain `KeyValueStorage` can no longer stand in for a `SecureKeyValueStorage`.
  - `StorageError` gains `AccessDenied`, `Unsupported(reason)` and `InvalidValue`, and `StorageOperation` gains `ENSURE_KEY` and `CHANGE_KEY`: an exhaustive `when` over either must handle them. A failure of `ensureKey()`, of `probeDesktopKeyStore()` or of `androidKeySecurityLevel()` that is not one of the typed cases is `OperationFailed(ENSURE_KEY, key = null)` on every platform; one of `AppKeyEncryptedKeyValueStorage.changeKey` is `OperationFailed(CHANGE_KEY, key = null)`. `StorageOperation`, `UnsupportedReason` and `SecureStorageProtection` may gain values in a minor version: give a `when` over any of them an `else` that treats an unknown value as a failure to log, never as a reason to retry or to delete.
  - `StorageError.Undecryptable.key` is now `String?`. `null` means the whole store cannot be read (its key is lost or replaced, or its file does not parse): ask the user to sign in again. On an OS-key store `clear()` still succeeds then (and `remove` too when only the key is lost), and the next `put` starts a fresh key. Android and iOS keep naming the entry.
  - Typed reads (`getInt`, `getLong`, `getBoolean`) of an unparsable value and `put` of a key or value with an unpaired surrogate now fail with `InvalidValue` instead of `OperationFailed`: stop retrying them. The cause of an `InvalidValue` names the rule and never the stored value.
  - iOS: `createSecureKeyValueStorage(config, accessibility, accessGroup)` becomes `createSecureKeyValueStorage(config, options: IosSecureStorageOptions)`.
  - iOS: a missing entitlement or an access group the app is not in (`-34018`) is now `Unsupported(MISSING_ENTITLEMENT)` instead of `OperationFailed`; a cancelled or failed authentication of a user-presence item is `AccessDenied`; `errSecDecode` of a store-wide call (`ensureKey`, `clear`) is `Undecryptable(null)`.
  - iOS: `accessibility` now applies on every write, so existing items take the configured class on their next write. `clear()` now also removes the store's synchronizable (iCloud Keychain) items and, with `accessGroup = null`, only the items in the app's default access group: it used to delete the store's items in every access group the app belongs to, so a same-named store in a shared group is no longer removed. If the default group cannot be resolved, `clear()` fails and deletes nothing. Reads and writes of a store with `accessGroup = null` are not narrowed to the default group (see Known issues).
  - Android: `createSecureKeyValueStorage` gains `options: AndroidSecureStorageOptions`. Source-compatible, and a binary break for precompiled callers.
  - Android: secure entries are written with a version byte. A library version older than this one cannot read entries written by this one, so downgrading the library after upgrading loses the secure values written since. The first call that reaches the Keystore key re-encrypts the readable entries of the old format once (on the first `get` of an existing entry or on a `put`); after that an unversioned entry (pre-5.0 unbound, or 5.0 key-bound) is `Undecryptable`. A record named `.kmptoolkit.envelope-format` is reserved in the secure preferences file, and a key of that name is refused with `InvalidValue`.
  - Android: after a permanent Keystore key invalidation the store generates a new key. The invalidation is recognised at the first lookup of the key in a process by the platform's own verdict (`UnrecoverableKeyException("User changed or deleted their auth credentials")` with no cause, or a `KeyPermanentlyInvalidatedException` in the cause chain) and at first use by `KeyPermanentlyInvalidatedException`. Old entries are `Undecryptable(key)` and writes succeed (previously writes could fail for ever). Any other lookup failure (a cause-carrying `UnrecoverableKeyException`, a locked device, a transient or unknown fault) deletes nothing and answers `Unavailable`.
  - Desktop (`jvm`): store files, temporary files and lock files are created owner-only (POSIX 0600; on Windows an explicit ACL for the current user and SYSTEM), and the directories the library creates are 0700; an existing directory is never changed. An app that shared a store file with another OS user stops working: each user gets their own store. File systems without permissions (FAT, exFAT) are unchanged.
  - Desktop: writes to the plain store are coordinated across processes through a new `<file name>.lock` sibling (an empty file created by the first write and kept; a very long store file name gets a shortened, hashed lock name), which a directory listing of a store directory now shows; `clear()` keeps it. One 10 second budget covers both the in-process and the file-lock wait of a write: a write that cannot get both within it answers `Unavailable` and changes nothing (previously writes were uncoordinated and could lose updates). Plain reads take no lock and never wait. On a file system that refuses file locks (NFS without a lock daemon, some FUSE mounts) the plain store coordinates within the process only, as before; the encrypted desktop stores answer `OperationFailed` there.
- `kmptoolkit-storage-testing`: `InMemoryKeyValueStorage` gains the constructor parameters `protection` and `backing` (source-compatible with `InMemoryKeyValueStorage()`; a binary break) and implements `ensureKey()`. It is now safe to use from parallel threads (it was documented as single-threaded), and it behaves like the real stores for a cancelled caller: every operation throws `CancellationException` first, changes nothing, records no write and leaves an armed `failNextOperationWith` armed (it used to answer `Success` and write).
- `kmptoolkit-files`: `FileAccess.createDirectories` gains the parameter `ownerOnly` (default `false`); the old `(String, Boolean)` signature and its default-argument bridge leave the binary interface, so a library compiled against 5.0.0 that calls it must be recompiled, and implementations of `FileAccess` must add the parameter. `WriteOptions` gains the trailing field `ownerOnly` (default `false`); source-compatible for named and positional callers, while the constructor, `copy` and `copy$default` are replaced and `component7` is added, so a library compiled against 5.0.0 that builds or copies a `WriteOptions` must be recompiled. The internal `FileSystemOps` SPI (`@ToolkitInternalApi`) replaces `createDirectory(path)` and `createNew(path, protection)` with `createDirectory(path, ownerOnly)` and `createNew(path, protection, ownerOnly)`; application code does not implement it.

### Added

- `kmptoolkit-location`: geo math on validated coordinates: `distanceInMetersTo`, `initialBearingTo` (null when the direction is undefined), `destinationPoint` (any finite bearing), `boundingBox` with `GeoBounds` (`longitudeRanges`, `contains`, `orNull`; each edge is rounded outward by 5e-10 degrees, so a point exactly on the circle is never outside the box, and the longitude span is the full span when rounding cannot rule a pole out: use it as a prefilter and apply the exact `distanceInMetersTo` after it) and `angleDifference`. `GeoCoordinates.orNull` and `GeoBounds.orNull` build them from untrusted data.
- `kmptoolkit-location`: `LocationFix` (accuracy, altitudes with their datum, speed, course, simulated and approximate flags, platform details), `LocationReading` and `fixOrNull`, `LocationUnavailability`, `LocationAccuracy`, `CurrentLocationOptions` and `LocationUpdatesOptions` with platform slots.
- `kmptoolkit-location` (Android): `AndroidCurrentLocationOptions(source)`, `AndroidLocationUpdatesOptions(source, maxUpdateDelay)`, `AndroidLocationSource` (`AUTO`, `FUSED`, `GPS`, `NETWORK`, `PASSIVE`), `AndroidFixDetails(provider, elapsedRealtimeNanos)` and `LocationFix.androidDetails`. The framework `FUSED_PROVIDER` is used on API 31 and above when the device has it (never Play Services). `AUTO` chooses among the sources that are switched on. A named source that is switched off answers `SERVICE_DISABLED` at once instead of `NO_FIX` after the timeout. An `AUTO` stream on a device that refuses the app one source of its row (an approximate-only app on Android 10 and lower is refused GPS) keeps the source it can use and reports `SERVICE_DISABLED` while that source is off; it ends with `PERMISSION_MISSING` only when the service is on and every source refuses, and the permission is read again before it ends, so a grant that arrives at that moment is not lost. A failing platform read (cache, enabled state, permission) never throws into the system's location callback or out of `getCurrentLocation`, and a negative vertical accuracy nulls both altitudes, as on iOS.
- `kmptoolkit-location` (iOS): `IosCurrentLocationOptions`, `IosLocationUpdatesOptions` (`pausesLocationUpdatesAutomatically` defaults to `false`), `IosActivityType`, `IosDesiredAccuracy`, `IosFixDetails` and `LocationFix.iosDetails`. The documented minimum is iOS 15. The accuracy is mapped per request, invalid fixes are dropped, and `SERVICE_DISABLED` is reported once per switch-off even when iOS also reports `kCLErrorDenied`. A `kCLErrorDenied` while authorization stays granted stops the updates, emits `NO_FIX` once and holds until the authorization changes or the app becomes active.
- `kmptoolkit-location`: `LocationProvider.observeLocationEnabled()` on Android and iOS, the device-wide location service state as a distinct flow that starts no location updates.
- `kmptoolkit-location`: `observeLocation` is conflated end to end on both platforms (a busy collector skips intermediate readings and ends on the newest, a terminal reading is never skipped), and a stream whose registration fails leaves no listener behind.
- `kmptoolkit-location`: `HeadingProvider`, `Heading` and `ScreenRotation`, a compass heading for the screen as drawn, with true north, accuracy and a calibration flag. `observeHeading` validates `minChangeDegrees` at the call and measures the minimum change from the last emitted heading across the 0/360 seam. Both providers release their sensor, position and manager resources whatever fails during registration or release (also a `Logger` that throws); the iOS provider never shows `trueHeading` while location is not authorized and dismisses the calibration overlay it allowed after the updates stop; the Android provider reports `needsCalibration` from the accuracy of every sample.
  - Android `createHeadingProvider(context, options, logger)` over the rotation vector (else the geomagnetic rotation vector, else the accelerometer with the magnetometer); `AndroidHeadingOptions(sensor = AndroidHeadingSensor.AUTO | ROTATION_VECTOR | GEOMAGNETIC_ROTATION_VECTOR | ACCELEROMETER_MAGNETOMETER)`. True north comes from `declinationAt`, without any permission, or from the newest permitted fix.
  - iOS `createHeadingProvider(showsSystemCalibration, logger)` over `CLLocationManager` heading updates, one manager per collection, with `screenRotation` as `headingOrientation`. True north is reported only while location is authorized.
- `kmptoolkit-location` and `kmptoolkit-location-testing`: a `jvm` target. On the desktop the geo math is real and `createLocationProvider()` / `createHeadingProvider()` answer the typed unsupported states (`UNSUPPORTED`; `isAvailable == false`): there is no desktop location source and no IP lookup. `kmptoolkit-location` depends on `kmptoolkit-core` (`api`).
- `kmptoolkit-location-testing`: `FakeHeadingProvider` and `fakeFix(...)`.
- `kmptoolkit-logging`: a `jvm` target. `platformLogSink()` on the desktop JVM writes `<L>/<tag>: <message>` and the stack trace to standard error, each event with one `print(String)` call, so concurrent events never interleave. The sink holds no lock of its own, so a throwable whose `getMessage` logs cannot deadlock against a concurrent event. When an app has replaced standard error with a `PrintStream` subclass, the call runs under that stream's own monitor, exactly as `System.err.println` would lock it, so the lines of events from several threads cannot interleave there either, and the sink can deadlock only where `System.err.println` on the same stream would. Output that anything else writes to standard error is not ordered against the sink's events.
- `kmptoolkit-permission` (iOS): `requestTemporaryFullAccuracy(purposeKey)` asks iOS for temporary full location accuracy from `Limited`; it is not serialized with a `PermissionController`'s requests. `IosPermissionOptions.temporaryFullAccuracyPurposeKey` makes `request(CommonPermission.Location)` from `Limited` offer the same upgrade, as Android already does. A configured key that is absent from `NSLocationTemporaryUsageDescriptionDictionary` makes `createPermissionController` throw `IllegalStateException` naming it.
- `kmptoolkit-storage`: `EncryptedKeyValueStorage` (the shared shape of the encrypted stores: `protection`, `ensureKey()`), `SecureStorageProtection` and `UnsupportedReason`. A store says what protects its data (`OS_KEY_STORE_APP_ISOLATED`, `OS_KEY_STORE_USER_SCOPED`, `PASSPHRASE`, `APP_PROVIDED_KEY`, `NONE`) and why it cannot work in the current environment, and never falls back to a weaker store on its own. `ensureKey()` resolves and verifies the store's key now (creating it when there is none yet, except on iOS, where it is a non-prompting query), without reading or writing a value, so the one prompt or passphrase check a platform may need happens where the app chooses; skipping it is always safe.
- `kmptoolkit-storage` (desktop `jvm`): `createSecureKeyValueStorage(directory, config, options)`, a `SecureKeyValueStorage` whose data key lives in the running operating system's key store (the macOS login keychain, Windows DPAPI, the Linux Secret Service) and whose data is an encrypted file (`<name>.kmptoolkit.securestorage.bin`). It never touches the operating system before the first call. `DesktopSecureStorageOptions(itemLabel, allowUserInteraction)`, `probeDesktopKeyStore(options)` and `DesktopKeyStore` (`MACOS_FILE_KEYCHAIN`, `WINDOWS_DPAPI`, `LINUX_SECRET_SERVICE`, `LINUX_SECRET_PORTAL`) answer which key store a secure store would use now, or the typed reason there is none, without prompting and without reading, creating or deleting a key; the probe answers within 10 seconds even when the operating system hangs. Every native call that cannot show a dialog has the same 10 second limit; one that may show a dialog has none and stays cancellable.
- `kmptoolkit-storage` (desktop `jvm`): `createAppKeyEncryptedKeyValueStorage(directory, config, key)` and `AppKeyEncryptedKeyValueStorage.changeKey`: an encrypted store whose data key is wrapped by a key your app provides, `AppEncryptionKey.Passphrase` (PBKDF2-HMAC-SHA256, 600 000 to 10 000 000 iterations) or `AppEncryptionKey.Raw` (256 bits). It makes no operating-system call and works on every OS and on JDK 21 without the JNA artifact. A wrong key is `AccessDenied` on every operation and changes nothing; an empty passphrase, or one with an unpaired UTF-16 surrogate, is `AccessDenied` as well (the JDK would otherwise turn the surrogate into `?`, so two passphrases could derive one key).
- `kmptoolkit-storage` (desktop `jvm`): how the encrypted desktop stores behave under failure is typed, not thrown. A file that cannot be read with the store's key is moved aside (quarantined, never deleted) and a new key starts on the next `put`; a crypto provider that fails in any way (a PKCS#11-backed provider under a FIPS-configured JDK, a failing random source) answers `OperationFailed` and changes nothing, and is never read as a lost key or a wrong passphrase; a `put` that would pass the 256 MiB file limit, and an entry name over 65,535 UTF-8 bytes, are refused with `InvalidValue` before anything is written; a store call never leaves an interrupt status on a thread it found clear. The platform notes hold the full rules and the exact limits of wiping a passphrase.
- `kmptoolkit-storage` (desktop `jvm`): on JDK 22 and newer the operating system is called through the JDK's Foreign Function and Memory API, with no third-party dependency: macOS Security.framework, Windows DPAPI and the Linux Secret Service (libsecret 0.19 and newer; the Flatpak portal is detected on 0.20.1 and newer). The binding ships in the `kmptoolkit-storage` jvm jar and is loaded only when a secure call needs it. Native copies of a key that the library allocates (keychain add buffers, DPAPI and libsecret buffers) are zeroed before release; the read-only `CFData` of a keychain read is copied out and released unmodified. Pass `--enable-native-access=ALL-UNNAMED` to the JVM (JDK 22 and newer print a warning without it for FFM, JDK 24 and newer for JNA; JDK 21 accepts and ignores the flag).
- `kmptoolkit-storage-jna`: a new optional artifact that lets the desktop secure storage run on JDK 21 (the macOS keychain, Windows DPAPI and the Linux Secret Service through JNA). Adding the dependency is the whole opt-in; it has no public API and ships its own ProGuard rules. It depends on `net.java.dev.jna:jna-jpms` 5.16.0, the version `kmptoolkit-video-player-vlcj` already resolves. On JDK 21 without it every call of the OS-key store answers `Unsupported(UNSUPPORTED_RUNTIME)`. On Linux it reports the Flatpak Secret portal only when libsecret selected its file backend, like the FFM binding. It is a bridge, deprecated once the suite's desktop baseline reaches JDK 22.
- `kmptoolkit-storage` (Android): `AndroidSecureStorageOptions(keyBacking, unlockedDeviceRequired, userAuthentication)`, `AndroidKeyBacking`, `AndroidUserAuthentication(validitySeconds, allowDeviceCredential)`, `androidKeySecurityLevel()` and `AndroidKeySecurityLevel`. `userAuthentication` binds the Keystore key to a time-bound user authentication: a call outside the validity window answers `AccessDenied`, the library shows no prompt (the app uses `BiometricPrompt`), a secure lock screen is required (otherwise `Unavailable`), and `allowDeviceCredential = false` needs API 30 (otherwise `Unsupported(HARDWARE_UNAVAILABLE)`). `ensureKey()` resolves the key through the same path as `get`; its failures are `Unavailable`, `Unsupported(HARDWARE_UNAVAILABLE)` or `OperationFailed(ENSURE_KEY)`.
- `kmptoolkit-storage` (iOS): `IosSecureStorageOptions(accessibility, accessGroup, synchronizable, userPresence)`, `IosUserPresence(policy, prompt)` and `IosUserPresencePolicy` (`USER_PRESENCE`, `BIOMETRY_ANY`, `BIOMETRY_CURRENT_SET`). `userPresence` gates every read behind the system sheet (one item per key, so every `get` prompts; cancelling the waiting coroutine dismisses it). `synchronizable` stores items in iCloud Keychain and needs a portable accessibility (`AFTER_FIRST_UNLOCK` or `WHEN_UNLOCKED`). `ensureKey()` is a non-mutating, non-prompting attribute query. The non-published `storage-ios-harness` is an iOS simulator host app that runs real Keychain round trips; it accepts `--run-automatic`, prints one verdict line per automatic case (`PASS`, `FAIL`, `FAIL (timed out)` after 120 s, or `SKIPPED` when the simulator lacks the case's precondition) and a final `HARNESS DONE cases=<n> passed=<p> skipped=<s> notPassed=<k>` line.
- `kmptoolkit-storage-testing`: `InMemoryKeyValueStorage.Backing` (share one between instances to model a process restart or a second process) and `InMemoryKeyValueStorage.failEveryOperationWith` (a failure that stays until set back to `null`).
- `kmptoolkit-files`: `WriteOptions.ownerOnly` and `FileAccess.createDirectories(path, durable, ownerOnly)`. The temporary file of an atomic write is created readable and writable by its owner only before the rename (POSIX 0600; on Windows an explicit DACL granting only the user of the process token, qualified as `DOMAIN\name`, and SYSTEM, with no inherited entry at creation, and not protected against a later re-propagation from the parent). Every directory the call creates, including through `createParentDirectories` and `tempDirectory`, is created 0700 (on Windows the same DACL, inheritable). An existing directory is never changed. It protects reading, not replacement: a cross-volume `move` or `copy` of the file uses a default-access temp file. A volume without permissions (FAT, exFAT), Android and iOS accept the request and ignore it. On Windows a failed account lookup fails the write with `FileError.Io` instead of creating an unrestricted file.
- `kmptoolkit-files`: `KeyedMutex.withLock(key, timeout, onTimeout, action)`, `@ToolkitInternalApi` (cross-module support for `kmptoolkit-storage`, not part of the public contract): waits for the key at most `timeout` and runs `onTimeout` instead; the action is never timed.
- `kmptoolkit-files-testing`: `FakeFileAccess.isOwnerOnly(path)` reports whether an entry was created owner-only (recorded, never enforced), and `FileAccessContract` gains `createDirectoriesOwnerOnlyGivesTheSameResults` and `writeAtomicallyOwnerOnlyGivesTheSameResults`.
- `docs/kmptoolkit-storage`: a migration guide (`07-migrating-to-6.md`), a threat model and a desktop packaging section in `05-platform-notes.md`, and the Kotlin snippets of the storage documentation checked by a build: the desktop and shared ones compiled as a consumer (`docs-samples`, not published) and run against the fake native binding, the Android ones run on the Android host, the iOS ones compiled.

### Deprecated

- `kmptoolkit-storage`: `getStringOrNull`, `getStringOr`, `getIntOr`, `getLongOr` and `getBooleanOr` on an `EncryptedKeyValueStorage` receiver (a warning): a default turns an unreadable store into "absent", so an unreadable token reads as "signed out". Replace them with `get()` and explicit failure handling. `InMemoryKeyValueStorage` is a `SecureKeyValueStorage`, so a test that uses it as a plain store and calls these helpers on a variable of the fixture's type gets the warning too: declare the variable as `KeyValueStorage`.

### Changed

- `kmptoolkit-storage`: every `StorageResult`-returning function carries Kotlin's return-value-checker annotation (`@MustUseReturnValues`). A consumer who enables the checker gets a warning for an ignored result; one who does not is unaffected.
- `kmptoolkit-storage` (security): `StorageResult.Success.toString()` no longer contains the value it holds; it prints `Success(value=<redacted>)`. A result read from an `EncryptedKeyValueStorage` carries a decrypted secret, and logging the result, a collection holding it, or a failed assertion over it used to copy that secret into logs and crash reports. `equals`, `hashCode`, `component1` and `copy` still use the value; a failed `assertEquals` between two successes prints the same text for both, so compare `.value`.
- `kmptoolkit-storage` (Android): the key lock is per alias instead of global, and a resolved key is read without a lock.
- `kmptoolkit-storage`: the documented minimums are Android API 24, iOS 15 and JDK 21 on desktop. The POM description of `kmptoolkit-storage` names the desktop secure storage and no longer claims that every identifier is derived from the application id.
- `kmptoolkit-storage-testing`: `InMemoryKeyValueStorage.writes` and `contents` return a caller-owned, mutable copy on every read (they used to return the fixture's own list, or a read-only collection for 0 or 1 entries), and under concurrent writers the order of `writes` is the order the records landed.
- Build: the internal `kmptoolkit.ffm` convention plugin compiles native-call code against JDK 25 at bytecode level 21, checks it against the JDK 22 API in every build, and resolves its JDK toolchains only when a test JVM starts.
- `kmptoolkit-storage` (jvm): `kmptoolkit-core` is now an `api` dependency (compile scope in the POM instead of runtime), because the public desktop seam carries `@ToolkitInternalApi`; there is no API change.
- Build: `check` of `kmptoolkit-storage` now also runs the fake-library tests of `src/jvmFfmTest` (`jvmTestFfm`); the real-store classes still skip unless `-Pkmptoolkit.secretstore` selects them.
- `kmptoolkit-systembars` (Android API 26+): `AutoSystemBarsIconStyle` reads what its window draws under each bar, including views outside the wrapped content, the window background and the bar background colours the window's own `DecorView` draws, instead of the wrapped content only; it no longer records the content into an offscreen layer every frame. Bars are still read where Compose reports their insets.
- `kmptoolkit-systembars`: `AutoSystemBarsIconStyle`'s `onSampled` now includes the window copy (Android 8.0+), and its documentation states that it also fires for skipped attempts, as it always did.
- `kmptoolkit-systembars`: after three consecutive sample attempts that read nothing (a failed copy, no window, the API 24-25 `WebView` skip), `AutoSystemBarsIconStyle` withdraws its icon claim, so the bars follow the base configuration until a read succeeds again. An empty capture (nothing drawn yet) no longer counts as a successful sample.

### Fixed

- `kmptoolkit-location`: a cached fix older than `maxAge` is no longer returned before a fresh one is tried (Android).
- `kmptoolkit-location` (Android): the one-shot call asks the available sources at once and takes the first valid fix, so a silent GPS indoors no longer burns the whole timeout before the network provider is asked.
- `kmptoolkit-location`: Android and iOS end the stream the same way on a missing permission, and the reason is typed on both.
- `kmptoolkit-location` (iOS): the accuracy is mapped per request, `kCLErrorLocationUnknown` is ignored, authorization is answered at once instead of after the timeout, and invalid fixes are dropped. The device-wide service state is observable.
- `kmptoolkit-location` (Android): the device-wide service state is observable.
- `kmptoolkit-location-testing`: the fake is thread safe, can hold a one-shot call open, and proves release with counters.
- `kmptoolkit-permission` (iOS): `request(Collection)` answers every entry with its status read after the last prompt of the batch, not the status it had when its own prompt ended, so an entry that a later prompt of the same batch changed is no longer answered stale (for example `LocationBackground`, answered `Limited` before the temporary-full-accuracy prompt of `Location` in the same batch lifted it).
- `kmptoolkit-storage` (security): a typed read (`getInt`, `getLong`, `getBoolean`) of a stored value of another type no longer copies the value into the `StorageError.InvalidValue` it returns. The cause was the platform's parse exception, whose message quoted the stored text, so the decrypted secret of an encrypted store reached `toString()`, the cause chain, logs and crash reports.
- `kmptoolkit-storage` (desktop plain store): two processes writing one store no longer lose each other's updates; a write queued behind k others no longer waits up to k x 10 s instead of 10 s; a read no longer waits behind a write that waits for another process; a `get` racing another process's `clear()` no longer fails with `OperationFailed`; on Windows an open reader no longer makes another process's write fail. A lock file or store path that is a named pipe (or a link to one or to a missing target) fails with `OperationFailed` at once instead of blocking an I/O thread, an interrupted thread that takes the file lock fails its write instead of writing unlocked, and a failing SHA-256 provider no longer makes `createKeyValueStorage` throw for a file name of 233 bytes or more. The false sentence "two processes are not coordinated, keep one writer per file" is gone from the KDoc and the platform notes.
- `kmptoolkit-storage` (Android): a stored entry too short to hold its IV and tag no longer makes the Keystore provider's `IllegalBlockSizeException` report a readable 4.0.0/5.0.0 empty value as lost, and no longer keeps the one-time migration pass from finishing. A locked device, or any unproven failure, at the first key lookup no longer deletes the Keystore key. A key the platform reports permanently invalidated at the lookup (for example, for a key bound to `userAuthentication`, after the lock screen was removed) no longer leaves the store answering `Unavailable` for ever; it is replaced. A transient fault of the Keystore daemon at the first lookup (API 31 and later) no longer makes the store generate a new key over the existing one, which made every stored value `Undecryptable`: the key is looked up with `KeyStore.getKey`, so such a fault answers `Unavailable` and the key is kept. A key of another type filed under the library's alias is no longer taken for an empty alias and overwritten; the store answers `Unavailable` and leaves it alone.
- `kmptoolkit-storage` (Android): on API 31 and later a key created with `unlockedDeviceRequired` that is used while the device is locked now answers `Unavailable` (and `AccessDenied` together with `userAuthentication`) as documented. It used to answer `Undecryptable` for a read and `OperationFailed` for a write or `ensureKey()`, because the platform reports it as a plain `InvalidKeyException` around a `KeyStoreException`, not as `UserNotAuthenticatedException`; the stored value was never lost, and the key is no longer dropped and looked up again on each such call. From API 33 the library asks the platform (`KeyStoreException.requiresUserAuthentication()`); on API 31 and 32 it recognises the exact shape, only for a store opened with `unlockedDeviceRequired`.
- `kmptoolkit-storage` (iOS): an accessibility change did not reach existing items, and `clear()` missed synchronizable items and reached other access groups of the app (see Breaking). A `put` that raced another writer and a remover of the same key could fail with `OperationFailed(PUT, -25300)`; the write now retries "update, then add" in a bounded loop (eight rounds). With `accessGroup = null`, `clear()` resolves the default access group with a probe item that has an account of its own per call, so a probe left by an app extension in another group is no longer taken for the app's group, concurrent `clear()` calls no longer collide on it, and a probe whose add succeeded but reported no group, or that could not be deleted by group, is deleted by its own account before the failure is returned.
- `kmptoolkit-systembars` (Android): `AutoSystemBarsIconStyle` no longer draws the screen a second time to sample the bars. On API 26 and later it copies the window's last composited frame with `PixelCopy`. This fixes a `WebView` under the probe flashing blank and losing its CSS `backdrop-filter` layers, and an idle screen rendering a frame on every sample tick. On API 24 and 25, which have no window copy, the probe skips a sample while a `WebView` is attached anywhere in the same Compose view instead of disturbing it. RELEASING.md's systembars device check covers the `WebView` and idle-frame effects.
- The false documentation sentences of the storage documentation: the `WHEN_PASSCODE_SET_THIS_DEVICE_ONLY` KDoc (a removed passcode deletes the items, reads answer `Success(null)`), the claim that an ungranted access group is `OperationFailed`, and the claim that plain iOS writes cannot fail without saying which store.

### Known issues

- iOS: with `accessGroup = null`, `get`, `put` and `remove` still address every access group the app can reach (only `clear()` is pinned to the default group), so a same-named store in a shared group can be read, deleted or overwritten by a default-group store. When a `null`-group store and a same-named store in another group can coexist, give the `null` store an explicit `accessGroup` (to keep its existing items it must be the app's default group, the first entry of `keychain-access-groups` or the application identifier) or give the stores distinct names. Narrowing reads and writes would hide items created under an earlier default group, so they keep their 5.0.0 semantics.
- `kmptoolkit-files` and desktop storage on macOS: owner-only means the POSIX mode (0600 for files, 0700 for directories). An extended ACL entry that the parent directory marks inheritable is still inherited by the new file or directory, because the JDK cannot clear it (check with `ls -le`, clear with `chmod -N`); keep a store directory free of such entries.
- Android: on API 31 and 32 the recognition of a locked device for a store opened with `unlockedDeviceRequired` rests on the exact shape of the platform's exception, so another refusal of the same shape also answers `Unavailable` (a retry-later answer; the key is kept). A key generated with `unlockedDeviceRequired` but used by a store opened without the option reads `Undecryptable` while the device is locked on API 31 and 32. On API 24 to 30 a daemon death inside the key lookup looks like an empty alias, which no code can tell apart.
- Desktop, Linux: a `store` call that is already running when its 10 s limit passes cannot be stopped and may still land after another process's successful create of the key (the Secret Service replaces an item with the same attributes), so the first process's file can become unreadable after its next restart. It needs a stalled keyring at the moment two processes create the first key of one store; an app that runs several processes over one store creates the key once with `ensureKey()` before it starts them.
- Desktop: when a store file keeps changing under the recovery rounds, the last round fetches a key it never uses, which can cost one unneeded macOS prompt with `allowUserInteraction = true`. A passphrase is wiped from the library's own arrays, but the JDK's PBKDF2 keeps copies until garbage collection, and a passphrase that is not Latin text passes through the JDK normalizer's immutable Strings.
- Desktop, macOS: the keychain's `CFData` is not overwritten after a read (its bytes are read-only by Apple's contract); the library zeroes the copies it allocates itself. With `allowUserInteraction = false`, a -25300 on a store with entries answers `Unavailable`, never "key lost" (see the platform notes).
- Desktop: the library must be loaded once per JVM, in a shared parent class loader, wherever several processes write one store; with two copies in one JVM the cross-process lock is best effort.
- Desktop: before relying on the Windows DPAPI and Linux libsecret key stores, make the real-store runs of `RELEASING.md` (steps 2 to 4); see `docs/kmptoolkit-storage/05-platform-notes.md`.
- `kmptoolkit-systembars`: `AutoSystemBarsIconStyle` cannot see `SurfaceView` content on Android or non-overlay `UIKitView` content (a `WKWebView`, a map) on iOS, and does not sample a landscape side navigation bar; claim the icon axes with a `SystemBarsEffect` on such screens.
- `kmptoolkit-systembars`: on 4.x and 5.x a `WebView` under `AutoSystemBarsIconStyle` was reported (issue 13, on 4.0.0) to flash blank and lose its `backdrop-filter` layers; the cause is the probe's offscreen replay of the content on every sample. Workaround until 6.0.0: pause the probe with `enabled = false` while such a screen is shown, through a pause counter (`docs/kmptoolkit-systembars/03-guide.md`, "WebView, video and other platform views").

## [5.0.0] - 2026-11-14

### Breaking

- `kmptoolkit-uploader` SPI: `UploaderStore.insertKeep(record)` returns the new public
  `io.github.jamal_wia.kmptoolkit.uploader.spi.KeepResult` (`since 5.0.0`) instead of `Boolean`. Migrate `false` to
  `KeepResult.Kept` (a `PENDING` or `IN_FLIGHT` holder won: nothing inserted, nothing removed) and `true` to
  `KeepResult.Inserted(superseded)`, where `superseded` is the `PARKED` row the insert deleted, as it was just before
  the delete and read in the same atomic step, or `null` when no row held the identity (also for a `null`
  `uniqueKey`). If identity spellings make one insert remove several rows, return the earliest by insertion order.
  The engine needs the row to stop its attempt and cancel its upload, as it does for `REPLACE`.
  **Recompile every custom `UploaderStore`.** On iOS the klib signature changed, so the old build fails to link. On
  Android and the JVM the erased signature did not change (the old `Boolean` and the new `KeepResult` are both
  `Object` there), so a store compiled against 4.x still links and then throws a `ClassCastException` on every
  enqueue with `ConflictPolicy.KEEP`, the default policy; under `TransactionRunner.Direct` its row may already be
  written by then.
- `kmptoolkit-uploader-testing`: `InMemoryUploaderStore.insertKeep` returns `KeepResult` (a source break for a test
  that used its `Boolean`). `UploaderStoreContract` gains `insertKeepReturnsWhatItSuperseded` and
  `insertKeepReturnsNothingSupersededWhenNoParkedRowHeldTheKey` (`since 5.0.0`), so `verifyAll` runs 60 checks (it
  ran 58), and a store that returns `Inserted(null)` after it replaced a parked row now fails the contract.
- `kmptoolkit-uploader-sqldelight`: no API change. `insertKeep` returns the earliest `PARKED` holder. A holder in a
  state this build does not recognize is removed without being returned, so its upload is not cancelled.
- `kmptoolkit-uploader` (Android): `UploadTransportConfig` has a new constructor parameter (`journalDirectoryName`,
  last). Source compatible; code compiled against 4.x that calls its constructor or `copy` must be recompiled.
- `kmptoolkit-notification-testing` and `kmptoolkit-scheduler-testing`: `RecordingNotifier` and
  `RecordingAlarmScheduler` now record a snapshot of each notification or alarm taken at call time, so a later change
  to the caller's lists and maps does not alter a recorded call. A consumer test that compares `posted[i].notification`
  (or the one passed to `resultFor`) with `assertSame` or `===` now fails and must compare by value. No signature
  changes.

### Added

- `kmptoolkit-files` (Android, iOS, `jvm`): file-system primitives for shared code behind one `FileAccess`
  interface - atomic writes with a chosen durability (`Buffered`, `Synced`, `SyncedWithDirectory`, iOS
  `F_FULLFSYNC`), no-replace writes and moves, moves across volumes, bounded reads, recursive delete and tree size
  that never follow symbolic links, age-based leftover sweeps, free space at the nearest existing ancestor - with
  typed `FileError` results instead of exceptions; `KeyedMutex` and `PathLocks` for per-key coroutine locking;
  `Paths`, `FileNames` and `PathKey` with Windows rules (a path that starts with three or more separators, such as
  `///a/b`, is rooted, not absolute) and Unicode-safe case folding; `AppDirectories` for the app's private roots
  with backup exclusion; `withIo` for cancellable use from coroutines.
- `kmptoolkit-files-testing`: `FakeFileAccess`, an in-memory file system that runs the real engine, with fault
  injection, crash and power-loss simulation; `FileAccessContract` to check any `FileAccess` decorator.
- `kmptoolkit-uploader`: the outcome journal's directory name is configurable -
  `UploadTransportConfig.journalDirectoryName` (Android, handler transport) and
  `BackgroundUploadConfig.journalDirectoryName` (iOS); the default `kmptoolkit-uploader` is unchanged, so existing
  journals are found, and is public as `UploadTransportConfig.DEFAULT_JOURNAL_DIRECTORY_NAME` and
  `BackgroundUploadConfig.DEFAULT_JOURNAL_DIRECTORY_NAME`. On Android the name travels in the work request's input data
  (`UploadHandlerWorker.JOURNAL_DIRECTORY_NAME_KEY`); a job enqueued by 4.x has none and uses the default. The
  five-argument `BackgroundUploadConfig` constructor of 4.x stays (Swift and Kotlin callers that pass all five
  arguments keep working; other code compiled against 4.x must be recompiled).

### Changed

- `kmptoolkit-video-player`: the published playhead (`playbackPositionFlow`, `Playing`/`Paused.currentPosition`)
  never exceeds a known duration, although a platform can read a few milliseconds past the end of the source.
  An unknown length (`0`) is not clamped.
- `kmptoolkit-video-player` docs: an engine given to a second player is not shared; it reports only to the player that
  took it last, and the first player's `release()` disposes it under the second, which then stops responding. Create
  one engine for each player.
- `kmptoolkit-storage` (`jvm`) now depends on `kmptoolkit-files` (its atomic write and per-file lock). No store file
  name, file format or directory layout changes.
- `kmptoolkit-storage` (`jvm`): when the file system refuses an atomic rename, a write now fails with
  `StorageError.OperationFailed` instead of replacing the file non-atomically. On Windows, a replace blocked by
  another process holding the file open is retried for up to about 210 ms.
- `kmptoolkit-storage` (`jvm`, Windows): a store whose name is a reserved device name (`CON`, `NUL`, `COM1`...) can
  no longer be written (reads still work); 4.x wrote it on Windows 11 only.
- `kmptoolkit-storage` (`jvm`): the temporary file of a write is named `<file name><digits>.tmp` as before; for a store
  file name longer than 232 UTF-8 bytes the file name in it is shortened (cut to 215 bytes, then `~` and 16 hex
  characters of its SHA-256), so every store name that fits a file name stays writable.
- `kmptoolkit-uploader`: an `IN_FLIGHT` item whose type has no registered handler is parked once its lease has
  ended, not at once while an executor may still hold the lease. An item with a failure outside its handler pending
  and an unmet constraint now arms its alarm at the failure's backoff gate.
- `kmptoolkit-uploader` now depends on `kmptoolkit-files` (the outcome journals' writes and reads). The bytes of an
  entry and the directory layout do not change, and existing journals are found.
- `kmptoolkit-uploader` (iOS): an item id keeps its own text as the name of its temporary body and its journal entry
  only when no other id can fold onto it (a canonical upper-case UUID, or an id without an upper-case letter that is
  not shaped like a UUID); any other id gets a hashed body name and an escaped journal entry name (`~` marks an escape).
  Entries that a version before 5.0.0 wrote under the id's own spelling are still read, replayed by the sweep and
  replaced when the id writes again; a build older than 5.0.0 does not read an entry written under the new names.
- `kmptoolkit-uploader` (iOS): journal entries are written through a sibling `outcomes-partial` directory and synced
  to disk before they replace the entry, instead of Foundation's atomic write. Entries and leftovers of earlier
  versions are read and swept as before.
- `kmptoolkit-uploader` (Android): temporary journal files in `outcomes-partial` are named
  `.kmptoolkit-<digits>.tmp`; leftovers of either naming are swept after an hour, as before.
- `kmptoolkit-uploader-sqldelight`: a text that SQLite or a driver would change (a NUL, a lone surrogate, a leading
  U+FEFF or U+FFFE) is stored in a compact escaped form behind a marker and comes back exactly as it went in; every
  other text is stored as before, so rows written by 4.x read unchanged. The stored form of a row is bounded as
  well (2,048,000 bytes of UTF-8 for its text columns together, besides the 1 MiB of the texts as given): an insert
  over it is refused with `UploaderStorageException`, so a row the queue accepts always fits Android's cursor window.
  A build older than 5.0.0 does not decode an escaped row: it returns the escaped text, marker included, and does not
  find the row by the text that was enqueued; it reads every other row as before, so a downgrade is safe once no row
  with such a text is queued.
- `kmptoolkit-uploader`: `UploadRequest.toString()` and `UploadField.Text.toString()` no longer print the value of a
  header or of a text field (the header names, the field name and the length of its value are printed), so a bearer
  token or personal data no longer reaches a log or a crash report through a request.
- `kmptoolkit-uploader`: `UploadResponse.headers` is read-only in fact, not only by its type: a cast of the map, of its
  `keys`, `values` or `entries`, of their iterators or of an entry to a mutable type fails, where 4.x handed out a
  mutable map for two or more headers.
- `kmptoolkit-downloader` now depends on `kmptoolkit-files` (its lock registries, the Android tree walk, the no-replace
  rename and the SQLite sidecar names). The on-disk format and directory layout do not change; a unit whose id has an unpaired surrogate now
  gets hashed file names (Android could not create files named by such an id before).
- `kmptoolkit-audio-recorder` now depends on `kmptoolkit-files`. No file name or directory layout changes. It creates
  its directories through it (`createDirectories`), then checks that the path is a directory with links followed and
  writable: a link to a directory is accepted, a dangling link is not.
- `kmptoolkit-audio-recorder`: `RecordingStorage(directoryPath = ...)` and an explicit output path must be absolute for
  the file system the code runs on. On a Windows JVM, where host tests of an Android module run, a `/...` path is
  drive-relative and is rejected, like a blank or a relative one; Android and iOS are unchanged.
  `kmptoolkit-audio-recorder-testing`: `FakeAudioRecorder` accepts a host-absolute `directory` and explicit path as well
  as a POSIX-style one.
- `kmptoolkit-audio-recorder`: `stop()` fails with `EngineFailure(STOP)` and the state `Failed(error, outputPath)` when the
  output file is no longer a regular file once the encoder has finished (deleted, or replaced by a directory);
  `Completed` never names such a path.
- `kmptoolkit-audio-recorder`: the free space of an output path that is not an existing directory is reported as
  unknown (so the free-space check passes) on both platforms; Android used to report the usable space of a file
  that existed there.
- `kmptoolkit-storage` (Android): a secure value is bound to the key name it is stored under (the key name is
  authenticated data of the AES-GCM encryption), so a ciphertext copied to another key reads as `Undecryptable`
  (an entry written before 5.0.0 carries no binding until it is written again).
  Entries written earlier are still read, once more as unbound ones; the format on disk is unchanged, but a downgrade
  to 4.0.0 cannot read entries written by 5.0.0.
- `kmptoolkit-storage` (iOS): `put` of the key `AppleLanguages` on the plain store is refused with
  `StorageError.OperationFailed(PUT)`, since `NSUserDefaults` never reads that key back; before, it answered `Success`
  and then `null`.
- `kmptoolkit-downloader`: the whole transfer and commit of one unit is exclusive across every engine over one base
  directory in the process (storages from `createDownloaderStorage`): a second engine waits and then finds the
  resource available, and a cancel on an engine that does not hold the unit's lock leaves the temp file of the transfer
  in flight alone.
- `kmptoolkit-downloader`: a `ZipArchive` that the file system cannot hold as delivered (a name that is both a file and
  a directory, a name or path that is too long, two entries it stores as one) fails the commit with
  `ResourceIntegrityException` on both platforms, and the `availabilityMarker` must be a regular file spelled exactly
  like that.
- `kmptoolkit-scheduler` (Android): the saturation message and docs name a process death between arming a
  replacement and retiring the old alarm as a second cause; behaviour unchanged.
- `kmptoolkit-permission` and `kmptoolkit-activity` docs: an `ActivityAccess` must outlive the permission controller built
  over it, and a special-access request over a released access waits until its caller is cancelled.
- `kmptoolkit-permission` docs: a request cancelled while its dialog is up makes the next request wait on Android only;
  on iOS the queue is freed at once.
- `kmptoolkit-permission` (iOS): `openSettings` now also logs a warning when the settings URL cannot be built (a URL
  that could not be opened was already logged).

### Fixed

- `kmptoolkit-logging` (iOS): the iOS log sink writes an event's line and its stack trace in one step under a
  lock shared by every instance, so loggers on several threads no longer glue lines together or separate a trace
  from its event.
- `kmptoolkit-downloader`: an archive entry with thousands of path segments no longer exhausts memory or stalls in
  directory creation: a path longer than the platform allows fails the commit with `ResourceIntegrityException`
  before anything is created.
- `kmptoolkit-logging` (Android): the Android log sink no longer loses the stack trace of a cause chain that holds an
  `UnknownHostException` (`android.util.Log` renders such a chain as an empty string) and no longer hands a cyclic
  cause chain to `android.util.Log`, which looped forever. The chain is walked to its end with an identity-based
  visited set; a chain that holds an `UnknownHostException` or repeats a throwable is rendered by the sink with
  `stackTraceToString()` and no throwable is passed on, every other chain is passed through unchanged.
- `kmptoolkit-logging-overlay`: `LogOverlayState.asLogSink()` and `record()` no longer throw for a throwable whose
  `toString()` or `message` fails with an `AssertionError`, a `NotImplementedError` or (on Android) a `LinkageError`;
  they contain the same failures the logger contains for a sink, and let any other `Error` (a `StackOverflowError`,
  say) through.
- `kmptoolkit-language`: a supported code with no language subtag (private use `x-...`, grandfathered `i-...`) is
  matched by its whole text, so `fromId` returns `AppLanguage.System` for an unknown one, `byCode` returns `null`, and
  two such codes are no longer refused as a repeat.
- `kmptoolkit-video-player` (Android): a Throwable thrown while the Media3 player is built or reset, or its media
  source is built, reaches `VideoPlayerState.Error` as the same instance, also when kotlinx.coroutines stack-trace
  recovery is on (JUnit, Robolectric). A load failure whose cleanup also throws now reaches `Error` as the original
  Throwable, with the cleanup's exception suppressed (before, the cleanup's exception replaced it).
- `kmptoolkit-video-player`: a seek made just as the source reaches its end wins. When the player drops the
  completion reported before that seek as stale while it is `Playing`, it calls the engine's `start()` and
  `setSpeed` again, so an engine whose platform stops at its end resumes from the seek's target instead of staying
  stopped.
- `kmptoolkit-video-player`: `setVolume(-0f)` publishes `0f` on `volumeFlow`, not `-0.0f`, which a `StateFlow` treats as
  a different value.
- `kmptoolkit-video-player`: `prepare` ends in `Error` carrying the exception, and returns normally, when an engine's
  `load` throws a `CancellationException` of its own (a timeout inside the engine, say) while the caller is still
  active; before, the player went `Idle` and the exception reached a caller that was never cancelled.
- `kmptoolkit-video-player`: the engine never receives a seek target above `Long.MAX_VALUE / 1_000_000` milliseconds,
  whatever length it reports, so a platform's microsecond conversion cannot wrap; an engine reading that throws during
  a position poll settles the player on `Error` instead of ending the poll silently.
- `kmptoolkit-video-player`: a collector of `stateFlow`, or of any other flow of the player, that calls the player from
  inside an update (on an immediate dispatcher) sees the state the running transition is establishing, and the
  transition stops writing once the call has changed the player, so the call is never undone and a failure reported
  meanwhile is never lost to it. Several calls in one update each act on the state the previous one published: the
  player no longer shows `Playing` over a paused or unloaded engine, a collector's `setRepeatMode` is not undone (the
  engine is told the mode the flow holds), no engine call is made for a source that was unloaded, and none after
  `release()`.
- `kmptoolkit-video-player`: a `prepare` replaced by another `prepare` that a collector of a source flow called from
  inside its reset no longer leaves `stateFlow` on the old state while the engine holds no source; it shows `Preparing`
  for the newer call.
- `kmptoolkit-video-player`: a `prepare` called from an already-cancelled coroutine over a loaded source now stops the
  old source's polling and settles on `Idle` (or, when a collector calls `prepare` from inside the reset, on that
  call's `Preparing`), also when the engine's `release()` throws: the engine's exception is attached to the
  `CancellationException` as suppressed.
- `kmptoolkit-video-player-compose`: reading `VideoControlsScope.isPlaying` or `durationMs` no longer recomposes the
  reader on every position update, only when the value changes, as the KDoc states.
- `kmptoolkit-video-player-compose`: a drag on `VideoSeekBar` cancelled by a change of layout direction or thumb size
  now ends the scrub (`onScrub(null)`) instead of leaving the handle frozen and the controls open.
- `kmptoolkit-downloader`: a process killed while an archive resource is replaced or deleted, or during the first
  commit of an archive under a nested `relativePath` on Android, can no longer leave a tree that reads as available with
  files missing: the old tree is renamed into the storage's trash and deleted afterwards.
- `kmptoolkit-downloader`: a directory at the path of a non-archive resource no longer reads as an available resource,
  and the commit moves it aside and replaces it. Android used to fail every such commit until `deleteResource`; iOS
  deleted the directory in place.
- `kmptoolkit-uploader`: a `drain()` called from inside a handler's attempt, or overlapping another pass of the same
  engine, no longer starts that item a second time or loses the running attempt's withdrawal handle.
- `kmptoolkit-downloader` (Android): the resource-size walk no longer follows a symbolic link inside a resource
  directory: a link counted its target's size, and a link cycle recursed until the stack overflowed. Recursive deletes,
  which already removed a link as a link, now share the same walk.
- `kmptoolkit-downloader` (iOS): `getResourceSize` follows a symbolic link at the unit's path and reports the size of
  what it points to, as `isResourceAvailable` already did; it reported the size of the link itself.
- `kmptoolkit-downloader` (iOS): `getTempFileSize` and `tempFileState` follow a symbolic link at the temp path, as on
  Android; a dangling link is no temp file.
- `kmptoolkit-downloader`: a symbolic link in place of the storage's internal trash directory is removed instead of
  followed, so a sweep never deletes files outside the base directory.
- `kmptoolkit-downloader` (Android): an archive entry name is resolved without canonicalisation, so a climbing or
  over-long raw name fails the commit as `ResourceIntegrityException` on every runtime instead of as a plain
  `IOException` on some JDKs.
- `kmptoolkit-downloader`: replacing or deleting a `SqliteDatabase` resource now moves the previous database's `-wal`,
  `-shm` and `-journal` away together with it, so a log left by a reader is never replayed into the newly verified
  database. Close every connection to the database before its unit is committed again or deleted, and open none while
  it is. A commit that cannot move one of those files aside fails with `IllegalStateException` and keeps its temp file
  for the retry; `deleteResource` never throws for it and logs a warning instead (Android and iOS).
- `kmptoolkit-downloader` (Android): an `availabilityMarker` ending in `/` no longer matches a regular file of that
  name, as on iOS.
- `kmptoolkit-uploader`: a `KEEP` enqueue that supersedes a `PARKED` item now withdraws it like a `REPLACE` does:
  its running attempt is stopped and its upload is cancelled (an item parked at its re-hand and then enqueued again
  under the default `KEEP` no longer uploads twice). A `KEEP` refused by a `PENDING` or `IN_FLIGHT` holder cancels
  nothing. A consumer transaction that rolls back restores the row, but the cancel is not rolled back.
- `kmptoolkit-uploader`: one `drain()` call gives an item with no registered handler one turn, and an orphan park
  that throws no longer stops the items behind it.
- `kmptoolkit-uploader`: an effect that ran and was reported as delivered (or dropped) is never run again by the
  same process when only its confirming delete failed, whichever way it was reported and whichever engine of the
  process comes next. The process remembers such a row until a delete confirms it, and the drain retries only the
  delete, never the handler: for an engine built to replace a closed one, for an item reported through `settle` or
  through the upload channel (the outcome journal included), for a row whose withdrawal was rolled back or failed,
  for a delete that is retried while the item's type has no handler, its constraints are unmet or its backoff gate has
  not opened, and for a row that a later verdict (a park, a failure, a give-up with a park or a drop) would otherwise
  have buried. Such a verdict is not applied to a row whose delivery the process holds: the row is deleted instead,
  `settle` returns normally and an upload's `onSettled` does not run. The reverse order is covered as well: a row
  that a verdict parked before the delivery's delete failed (or while it was failing) is deleted by the drain like an
  active one, once per `drain()` call per row with a growing backoff and an alarm kept armed while the store keeps
  failing, and `settle` starts a drain pass even when its delete throws. A `KEEP` or `REPLACE` enqueue that
  supersedes the parked row before that retry succeeds still withdraws it, as the conflict policy says.
- `kmptoolkit-audio-recorder` (iOS): deleting a recording no longer removes a directory tree that replaced the output
  file.
- `kmptoolkit-audio-recorder` (iOS): a generated path no longer keeps a repeated or several trailing separators of
  `RecordingStorage.directoryPath`, and a file name is no longer returned in decomposed Unicode form instead of the form
  the caller wrote, so a path is the same string as on Android (`FakeAudioRecorder` already did this). The directory
  part of the root `/` is none, not `/..`.
- `kmptoolkit-audio-recorder`: a recording the system ends (storage low, an interruption, a silenced input) no longer
  ends as `Interrupted` for a file that was deleted or replaced by a directory meanwhile; it fails as
  `Failed(RecordingLost(reason, cause), outputPath)` and keeps the path, as `stop()` does for the same situation.
- `kmptoolkit-scheduler` (iOS): a `schedule` cancelled while the notification center was adding the request
  no longer leaves the alarm armed; the request is removed before the cancellation propagates.
- `kmptoolkit-scheduler` (Android): a `getSystemService(ALARM_SERVICE)` that throws (a restarting system server) no
  longer makes `schedule`, `cancel` or `cancelAll` throw; `schedule` answers `Failed(SchedulerUnavailable)` and the
  cancels log and return.
- `kmptoolkit-scheduler` (Android): an `Error` (such as `OutOfMemoryError`) thrown by `AlarmManager` while arming no
  longer leaves its `PendingIntent` slot occupied, so repeated failures cannot make the id answer `Failed` until
  `cancel(id)`.
- `kmptoolkit-notification`: a progress run that keeps posting frames inside one bucket for longer than the
  abandoned-run horizon (the larger of 120 times `minProgressInterval` and ten minutes) is no longer forgotten as if
  abandoned; only an id that sent no frame at all for that long is. Before, a slow download whose bar stayed in one
  tenth for over ten minutes had a redundant frame posted roughly every eleven minutes.
- `kmptoolkit-notification`: a progress run that stays live past the abandoned-run horizon no longer loses the memory
  of the frame on the tray when one later frame is refused by the platform; the next frame of the same tenth is
  coalesced instead of posted again.
- `kmptoolkit-notification` (Android): the notifier remembers only the latest channel spec per channel id, so a channel
  whose `description` changes over time no longer grows memory and per-post cost without bound; a changed spec is
  still re-applied.
- `kmptoolkit-permission-testing`: `FakePermissionController` no longer loses the answer of a request cancelled while
  `holdRequests` is `true`; the scripted outcome is stored when the hold is cleared, as both real controllers do, and
  of a cancelled batch only for the permission whose dialog was up.
- `kmptoolkit-permission` (Android): controllers built without an `activityAccess` share one activity tracker per
  `Application` instead of registering a new lifecycle callback each.
- `kmptoolkit-permission` (Android): a refusal flag the storage failed to clear when the permission was granted no
  longer turns a later system reset into `PermanentlyDenied`.
- `kmptoolkit-permission` (Android): a refusal learned through an entry that asks Android for the same permission string
  (`PhotoLibrary` and `AudioLibrary` below API 33, `Calendar` and `CalendarWriteOnly`) is now cleared for that entry too
  when the permission is granted, so a later system reset (an auto-reset of an unused app) no longer reads
  `PermanentlyDenied` for it and the request shows its dialog.
- `kmptoolkit-permission` (Android): after a cancelled request's dialog stayed up past the 30 second wait, later
  requests no longer launch on the host while that dialog is still pending (a host of your own that keeps one
  callback slot could otherwise deliver the old answer to the new request); they fail at once like a refused launch.
- `kmptoolkit-permission` (Android): a special-access request made while a cancelled request's permission dialog is
  still up now waits for that dialog (at most 30 seconds) instead of opening its Settings screen over it.
- `kmptoolkit-permission` (Android): the default host no longer leaves a request code in the activity's result registry
  (and its saved state) for every finished dialog.
- `kmptoolkit-video-player-javafx`: on macOS a speed given to a playing player right after a seek (`seekTo()`,
  `seekForward()`/`seekBackward()` or `replay()` while playing, `stop()` followed by `play()`, or playing a completed
  clip) could leave the player `Playing` with its playhead standing still for good. Such a speed is now held back
  until at least 300 ms after the seek and the playhead has moved on, so it takes effect up to about half a second
  later (longer when the speed in use is below 1x: about 0.7 s from 0.5x, about 1.1 s from 0.25x). This includes a
  speed given soon after a resume (or a first play) and then a seek, and a speed given right after the wrap of a
  looping clip (which restarts with a native seek), which used to be written at once.
- `kmptoolkit-video-player-javafx`: on macOS a speed changed shortly after a play near the start of a clip, once the
  clip has started playing, can no longer freeze the playhead; for that moment the speed arrives after about 200 ms of playback.
- `kmptoolkit-video-player-javafx`: a `play()` that follows a speed written while the player was not playing within
  about 200 ms now waits for the rest of those 200 ms on every resume path but one, not only on a resume away from the
  start (the exception is a `play()` from within about 100 ms of the start at a speed other than 1 with no seek
  pending, which seeks to where it stands and plays at once), and a speed given while it waits is held and given after
  the play. The held speed that `pause()`, `stop()` or the end of a clip writes is written after the native pause
  instead of before it, while the decoder still ran, and a second `play()` while the first one waits no longer plays at
  once inside that gap. A `seekTo()` during that wait no longer leaves a later resume giving the speed right after its
  play. A `play()` right next to a speed change can start up to 200 ms late.
- `kmptoolkit-video-player-javafx`: on macOS a resume at a speed other than 1 with no seek pending no longer gives the
  speed about 0.17 s after `play()` when the first reported time after the resume is stale; the speed is given once
  the playhead has really moved about 200 ms, as documented.
- `kmptoolkit-video-player-javafx`: a speed given to a playing clip right after a seek is no longer given early when the
  time reported after the seek is stale or steps back; the count of the playhead's 200 ms starts over on such a
  reading, so the speed is given once the playhead has really moved, as documented.
- `kmptoolkit-video-player-javafx`: a speed that waited after a seek, a loop wrap or the end of a clip is no longer
  written on a reading that arrives after `pause()`, and the return to normal speed at a loop wrap that JavaFX delivers
  after a `pause()` counts as a write while not playing, so a `play()` right after the pause waits out the 200 ms idle
  gap instead of starting inside it. The same holds while a later `play()` is still waiting: a wrap delivered then
  counts as such a write and the waiting `play()` checks the gap again before it plays, and no speed (a held one, or
  one an earlier `play()` from the JavaFX thread left pending) is written before that `play()`.
- `kmptoolkit-video-player-javafx`: a speed given while a `play()` waits is no longer lost when a looping clip wraps
  meanwhile (including a speed of 1, which could leave the clip at the old speed), and it wins over an older speed held
  for a wrap that came before it; the end of a clip cancels a waiting `play()` completely, so a speed given after it is
  no longer swallowed and that `play()` can no longer run a second time.
- `kmptoolkit-video-player-javafx`: a speed asked for while an earlier one still waited to be given is no longer lost
  when it equals the speed the player was set to before (on macOS the clip stayed at normal speed, and asking for the
  same speed again did not help).
- `kmptoolkit-video-player-javafx`: an interrupted first `isJavaFxMediaAvailable()` no longer disables JavaFX for the
  rest of the process (nor does a first load whose worker thread is interrupted), the interrupted thread keeps its
  interrupt status, and a toolkit the engine started keeps implicit exit off when that first start had to be retried
  (when the retry is made off the JavaFX thread).
- `kmptoolkit-video-player-javafx`: on macOS a looping clip at a speed other than 1 that was paused right as it
  wrapped no longer stands still at its start now and then when it is played again, however long the pause.
- `kmptoolkit-video-player-javafx`: switching `RepeatMode.One` on at the very moment a clip ends no longer leaves the
  player `Playing` at the end without looping or completing; the clip starts over and loops.
- `kmptoolkit-uploader`: `ExponentialBackoffRetryPolicy` follows the documented `min(maxDelayMillis, base * 2^(n-1))`
  for every failure count: it no longer stops doubling at `2^20` times the base (a 1 ms base under a one-hour ceiling
  stayed at about 17 minutes), and a count of `Int.MIN_VALUE` is read as `1`, as documented, instead of as a huge one.
  An item that already holds `Int.MAX_VALUE` failures is still parked or dropped by its give-up policy instead of its
  count wrapping negative.
- `kmptoolkit-uploader` (Android): an answer without a final HTTP status (a non-HTTP reply, or an interim `1xx` handed
  back as the answer) is a `TransportFailure` instead of `Completed` with that status, and an answer body that
  declares a `Content-Length` (with no content encoding or chunked transfer) is read up to that length, so bytes a
  confused server or proxy sends behind it are not part of the captured body.
- `kmptoolkit-scheduler`: `schedule` (Android, iOS) and `cancelAll` (iOS) copy the alarm's payload or the ids when they
  are called, not after they have waited for the scheduler's lock, so a caller that edits or reuses its map or
  collection meanwhile no longer changes the alarm armed or the ids cancelled.
- `kmptoolkit-notification`: `post` takes one copy of the caller's `actions`, `contentExtras` and `actionIcons` before
  it suspends, and renders the frame, compares it with the progress baseline and writes the tap target from that copy,
  so a caller that edits its own lists and maps while a post is in flight (or edits and restores them) can no longer
  make the tray show something other than the baseline describes, or a later frame compare equal to itself.
- `kmptoolkit-video-player-vlcj`: a seek in flight when the source's end is reported is no longer lost: the player
  resumes from the seek's target when it plays again.
- `kmptoolkit-video-player-vlcj`: between the wrap of a looping source and its restart the position reads the start,
  not the end of the cycle that ended.
- `kmptoolkit-video-player-vlcj`: a libvlc clock read that throws no longer stops the position updates; the last known
  position stands and the next poll reads again.
- `kmptoolkit-video-player-vlcj`: a volume or rate that libvlc refuses when output begins no longer leaves a pending
  seek unapplied.
- `kmptoolkit-video-player-vlcj`: a picture of more than `Int.MAX_VALUE` pixels is dropped instead of being given an
  array of a wrapped size.
- `kmptoolkit-video-player-vlcj` and `kmptoolkit-video-player-javafx`: a classpath `Asset` whose name has a character
  outside the Basic Multilingual Plane (an emoji) plays, from a directory and from a jar.
- `kmptoolkit-video-player-vlcj`: the temporary copy of a jar asset keeps the asset's extension only when it is plain
  (1 to 16 letters, digits, `_` or `-`); any other extension becomes `.tmp`.
- `kmptoolkit-video-player-javafx`: a jar asset served by a class loader that does not percent-encode its URLs now
  plays.
- `kmptoolkit-video-player-javafx`: a `VideoSource.File` that cannot be read fails at once with
  `FileNotFoundException` instead of with a `MediaException` after several seconds.

### Known issues

- `kmptoolkit-video-player-javafx`: on macOS, releasing a player of a video source, or preparing a new source on it,
  right after `play()`, `seekTo()` or a resume can crash the JVM inside CoreVideo (an OpenJFX defect in
  `AVFMediaPlayer`, not catchable from Java). Debounce rapid source switches; see `05-platform-notes.md`.
- `kmptoolkit-video-player-javafx`: a `stop()` or `seekTo()` in the instant between JavaFX reaching the end of a clip
  and delivering that end can still be followed by `Completed`.
- `kmptoolkit-video-player-javafx`: on macOS a speed written right after the engine's own seek to the start (a first
  play at a speed, or a resume within about 100 ms of the start) left the playhead standing still once in 120 probe
  rounds.
- `kmptoolkit-video-player-javafx`: a looping clip shorter than about 0.6 s plays every cycle after the first at normal
  speed when a speed other than 1 is set (between about 0.6 and 1 s the speed returns late in each cycle).
- `kmptoolkit-downloader`: everything under the base directory must lie on one volume, and the storage does not look
  for a boundary: a directory on the way to a unit's `relativePath` that links to another volume (or is a mount point)
  is one. Behind it a `ZipArchive` unit cannot be replaced (the commit throws `IllegalStateException`; on Android even
  its first commit throws); a `SqliteDatabase` unit is committed once, but a later commit throws
  `IllegalStateException` and `deleteResource` only logs a warning and leaves the database where it is. An `Opaque` or
  `SqliteDatabase` unit reaches its path by copying the temp file there, and that copy is not atomic (on Android it
  writes straight into the file at the resource path, on iOS it removes the old file first), so a process killed
  during it can leave a partial file that reads as available. Keep every unit's resource on the volume of the base
  directory; see `05-platform-notes.md`.

## [4.0.0]

Source compatible with 3.0.x, except for implementations of the opt-in `ToolkitInheritanceApi` interface
`VideoPlayer`, which must implement the new abstract `playbackSpeedRange` (see Added), and binary
compatible apart from the one recompilation case named under Breaking; the behavior changes of this
release are listed there.

### Breaking

- `kmptoolkit-audio-player` (iOS): the default `coroutineContext` of `createAudioPlayer` is now
  `Dispatchers.Main` (it was `Default`), so `AVPlayer` is only touched from the main thread. Position
  updates need a free main thread; pass `Dispatchers.Default` to restore the 3.0 behavior.
  `AudioPlayer.prepare` is documented as having no built-in deadline.
- `kmptoolkit-audio-player` and `kmptoolkit-video-player`: a source whose length is not known
  (duration `0`) that plays to its end now completes as `Completed(duration = where it ended)` with
  the playhead left there, instead of `Completed(0)` with the playhead thrown back to `0`, and that
  length then counts as known for the loaded source. `FakePlaybackEngine.completePlayback()` and
  `FakeVideoPlaybackEngine.completePlayback()` leave the playhead in place when `durationMs` is `0`.
- `kmptoolkit-audio-player` and `kmptoolkit-video-player`: `AudioPlayerConfig` and
  `VideoPlayerConfig` throw `IllegalArgumentException` for an infinite `minPlaybackSpeed` or
  `maxPlaybackSpeed`, which no platform can reproduce (NaN was already rejected). The signatures are
  unchanged.
- `kmptoolkit-audio-player`: the `PlaybackEngine.seekTo` contract. While `durationMs()` is `0` the
  target can be anything up to `Long.MAX_VALUE`, so a custom engine must saturate it to what its
  platform accepts instead of truncating it (the Android engine caps it at `Int.MAX_VALUE`).
  `FakePlaybackEngine` rejects a negative `durationMs`, in its constructor and its setter.
- `kmptoolkit-audio-recorder`: `RecordingStorage` rejects a `directoryName` that starts with `/` or
  contains a `.` or `..` segment, and a relative `directoryPath`; such values could place recordings
  outside the app-private directory. `FakeAudioRecorder.prepare` refuses a blank or relative
  explicit path like the real recorder and requires an absolute `directory`.
- `kmptoolkit-downloader`: committing a `ZipArchive` is stricter, and behaves the same on Android
  and iOS. The archive must end with a self-consistent end of central directory record, checked
  before anything is extracted, so an archive that is cut short, including one cut inside the header
  of an entry, fails. Entry names must be valid UTF-8 (an archive written in a legacy code page used
  to fail on Android and be extracted under mangled names on iOS). On iOS, an archive with a
  truncated or corrupt entry, an unsupported compression method, an encrypted entry, a stored entry
  with a data descriptor, a ZIP64 layout or an entry name that leaves the extraction directory used
  to commit with that entry skipped or cut short; it now fails. When the single root directory is
  moved up, a child whose name exists beside it as a file fails the commit instead of overwriting
  that file (Android). Such an archive now fails with `ResourceIntegrityException` and its temp file
  is deleted, so the engine downloads it once more and then reports `DownloadError.Corrupted`;
  Android used to report `DownloadError.Storage` and retried the same file on every request. Empty
  directory entries of a `ZipArchive` are now extracted. No API signature changes.
- `kmptoolkit-downloader`: an archive whose extracted tree lacks the unit's marker no longer
  replaces an available resource: the commit fails with `ResourceIntegrityException` (one fresh
  download, then `DownloadError.Corrupted`) and the old resource stays. A first commit of such an
  archive reports `Corrupted` instead of `Storage`.
- `kmptoolkit-downloader`: a `SqliteDatabase` resource without the SQLite file header, such as an
  empty or very short body, now fails the commit as corrupt instead of committing as an empty
  database. The row-count check now binds the meta key as a value, so a key that was escaped by hand
  (`ayah''s`) must be written plainly.
- `kmptoolkit-downloader`: a `relativePath` containing `..` that stays inside the base directory
  (such as `files/x/../a.bin`) can now be committed. The shipped storages use the lexically
  normalized path for every file operation, and `getResourcePath` returns that normalized path.
- `kmptoolkit-downloader-testing`: `FakeDownloaderStorage` mirrors the real storages in two more
  places: `markTempFileComplete` throws `IllegalStateException` when there is no temp file, and a
  successful `commitResource` makes the unit available. A test that relied on either old behavior
  must seed `tempFileStates` and stop adding the id itself.
- `kmptoolkit-language`: `createAppLanguageCatalog` rejects a `supported` list whose codes differ
  only by `_` versus `-` (`ar_EG` and `ar-EG`), or only by an extension or a legacy language code
  (`iw` and `he` were already rejected), as repeated codes.
- `kmptoolkit-language`: `isRightToLeft` and `AppLanguage(code)` report right-to-left for regional
  languages whose default script is right-to-left (`arz`, `ary`, `apc`, `azb`, `pnb`, `skr`, `mzn`,
  `glk`, `lrc`, `bgn`, `rhg` and 24 more, 35 in total); they were laid out left-to-right, so
  `AppLanguage(code).isLtr` flips for those codes.
- `kmptoolkit-language`: `resolveSystemLanguage()` matches the device tag by truncation
  (`zh-Hans-CN`, then `zh-Hans`, then `zh`), infers the Chinese script from the region (`zh-TW` is
  `zh-Hant`), then takes a same-language, same-script entry (`pt-BR` finds your `pt-PT`,
  `zh-Hans-CN` finds your `zh-CN`) before the fallback, and ignores `-u-` and `-x-` extensions
  (Android 14 regional preferences). A device that used to get the bare language can now get a more
  specific entry you offer, and a device that used to get the fallback can now get a match.
- `kmptoolkit-scheduler`: `AlarmSchedulerConfig` throws `IllegalArgumentException` when `alarmIdKey`
  or `alarmTypeKey` equals one of the module's own extra names (`kmptoolkit_alarm_fire_at`,
  `kmptoolkit_alarm_title`, `kmptoolkit_alarm_body`, `kmptoolkit_alarm_channel`,
  `kmptoolkit_alarm_payload`); such a config used to corrupt or drop alarms.
- `kmptoolkit-storage`: `put` of a key or value containing an unpaired surrogate answers
  `Failure(OperationFailed)` instead of `Success` followed by a lost or altered value (all shipped
  stores and `InMemoryKeyValueStorage`). A desktop store file that is not valid UTF-8 now fails
  every operation and is never rewritten, instead of having its undecodable characters replaced on
  the next write.
- `kmptoolkit-systembars`: `AutoSystemBarsIconStyle` rejects `intervalMs <= 0` with
  `IllegalArgumentException`; such a value used to spin the main thread once sampling started.
- `kmptoolkit-uploader` (iOS): the deprecated three-parameter `BackgroundUploadConfig` constructor no
  longer has default arguments (it had them in 3.0.0). Only a library precompiled against 3.0.0 that
  calls it with arguments omitted, for example `BackgroundUploadConfig()`, must be recompiled against
  4.0.0. Kotlin source code, Swift code and apps are unaffected.
- `kmptoolkit-uploader`: the engine honours a lease for at most 24 hours. A longer
  `AttemptResult.Detached` or `UploadTransport.leaseMillis` is shortened to 24 hours, and the item
  is re-handed after a day (the hand-off must already be idempotent). An in-flight item stored by an
  earlier version with a lease more than `clockAnomalyFactor` x 24 hours ahead is re-handed at the
  first drain after upgrading.
- `kmptoolkit-uploader-sqldelight`: a corrupt database file no longer silently recreates an empty
  queue on Android. `createUploaderStorage` now fails with `UploaderStorageException(OPEN)` and
  leaves the file untouched, the same as iOS. Handle it at launch (see
  `docs/kmptoolkit-uploader-sqldelight/03-guide.md`) or set
  `UploaderDatabaseConfig.recreateOnCorruption = true` to get the old behavior. Binaries
  compiled against 3.0.0 keep linking, including calls that omit every argument
  (`UploaderDatabaseConfig()`, `copy()`): the 3.0.0 constructor and `copy(name)` stay as hidden
  declarations with their 3.0.0 default arguments.
- `kmptoolkit-uploader-sqldelight`: an item whose text (payload, keys or tag) exceeds 1 MiB in UTF-8
  is refused with `UploaderStorageException`; such a row could not be read back on Android and made
  the whole queue unreadable.
- `kmptoolkit-uploader-testing`: `UploaderStoreContract` checks twelve more invariants (exact tag
  and unique-key matching, verbatim values, whole-row equality after guarded writes, absolute
  counters, insertion order under falling creation times, live observation, tail revival of a parked
  key, exact point reads, snapshot lists, one-winner races); a custom store that passed the earlier
  checks may now fail one.

### Added

- `kmptoolkit-activity`: `ActivityAccess.forEachResumedActivity` runs a block with every tracked
  activity resumed right now (split screen, freeform, activity embedding), earliest first. Its
  default body runs the block with `withActivity`'s activity, so existing implementations keep
  compiling.
- `kmptoolkit-downloader`: `DownloaderConfig` with `stallTimeout` (default
  `DownloaderConfig.DEFAULT_STALL_TIMEOUT`, 5 minutes; `Duration.INFINITE` turns stall detection off)
  and a `createDownloader` overload that takes it, placed right after `stateStore`. The existing
  overload is unchanged and behaves like `DownloaderConfig()`. A new guide,
  `docs/kmptoolkit-downloader/07-background-downloader.md`, states the contract for a
  `BackgroundResourceDownloader`: subscribe before enqueue, replay rules, the message phrasing the
  error classifier reads, what happens to the partial file, the iOS keep-alive recipe, the Android 15
  `dataSync` limit, and a thread-safe sample.
- `kmptoolkit-downloader`: `InvalidDownloadUnitException(unit, reason)` with `Reason { EMPTY,
  INVALID_CHARACTER, ESCAPES_BASE_DIRECTORY, RESERVED_INTERNAL_PATH }`. The shipped storages throw
  it for a `DownloadUnit.relativePath` that cannot be used safely; see the `relativePath` entry
  under Changed.
- `kmptoolkit-uploader`: an `UploadHandler` now receives what the server answered. The new
  `UploadResponse` (status code, headers with lowercase names, the start of the body, and
  `isBodyTruncated`) reaches the handler in `classify(payload, result, response)` and
  `onDelivered(payload, response)` for every answer — a 2xx, but also a 4xx or 5xx, whose body usually
  says why. `response` is `null` only when the server never answered. Header names that differ only in
  case are merged (values joined with `", "`, which is lossy for `Set-Cookie`: do not read cookies from
  it), and the headers are capped at 64 K characters of names and values together, the rest dropped.
  - `UploadHandler.maxResponseBodyBytes` (default `DEFAULT_MAX_RESPONSE_BODY_BYTES`, 64 KiB) caps the
    body. The engine enforces it: the value is clamped to 0..1 MiB, a body over it is cut and flagged
    with `isBodyTruncated`, and a limit of 0 delivers headers and status without a body. Truncation
    never causes a retry.
  - `UploadGateway.complete(itemId, response, engineWait)` lets a custom transport, and
    `kmptoolkit-uploader-testing`, report the full answer; the status-only `complete(itemId, result)`
    stays for a transport failure.
  - Both built-in handler transports read the response: Android from `HttpURLConnection` (the error
    stream for a 4xx/5xx), iOS from the background session's delegate. The body is never put into
    `WorkManager`'s data. An iOS body that arrives while the app is dead reaches the handler only when
    `BackgroundUploadRelaunch.handleEvents` is wired.
  - See `docs/kmptoolkit-uploader/03-guide.md` for the recommended recipe: the server answers `202`
    with a job id, and the client sends the item id as an `Idempotency-Key`.
- `kmptoolkit-uploader`: `BackgroundUploadConfig` (iOS) gains `requestTimeout` and `resourceTimeout`,
  applied to the background session's `timeoutIntervalForRequest` and `timeoutIntervalForResource`.
  The defaults are the system's own (60 s and 7 days), so behaviour does not change. Zero, negative
  and infinite values are rejected. The request timeout is an idle timeout, and a background session
  retries silently after it until the resource timeout runs out, so `resourceTimeout` bounds
  re-uploads; see `docs/kmptoolkit-uploader/08-upload-transport.md`. The three-parameter constructor
  stays as a deprecated overload (warning level, no default arguments), so Swift code calling
  `BackgroundUploadConfig(sessionIdentifierPrefix:lease:rehandFlushWindow:)` still compiles. In Kotlin,
  `BackgroundUploadConfig()` and any call that leaves a parameter out or names a timeout resolve to the
  new constructor; only a call that supplies exactly the three old arguments (positionally or by name)
  and no timeout lands on the deprecated one, with a warning. See Breaking for the one binary
  consequence.
- `kmptoolkit-uploader-sqldelight`: `UploaderDatabaseConfig.recreateOnCorruption` (default `false`).
  When `true`, `createUploaderStorage` deletes a database file it recognises as corrupt, including
  one damaged below a valid header, and opens an empty queue, on Android and iOS. This is what 3.0.0
  did on Android; see Breaking for the new default.
- `kmptoolkit-uploader-testing`: `UploaderStoreContract` gains twelve checks; see Breaking.
- `kmptoolkit-video-player`: `VideoPlayer.playbackSpeedRange`, the configured speed range, so a
  speed menu can offer only rates the player accepts. It is a new member of an interface that can
  only be implemented by opting in to `ToolkitInheritanceApi`; such an implementation must add it.

### Changed

- `kmptoolkit-downloader`: a failed transfer now keeps its partial temp file, so the next
  `ensureAvailable` resumes from it. The engine deletes it only on a user cancel, on bytes that fail
  their integrity check, on a `NotFound` (404/410) failure, or when the downloader reports `Cancelled`.
  Before, a final failure deleted it, which defeated resuming after a lost connection.
- `kmptoolkit-downloader`: retry policy of the group path. An attempt counts as progress only when it
  reports a fraction beyond the furthest any earlier attempt reported; a run of failures restarts on
  such progress and otherwise ends after three attempts. `NotFound` and `Unauthorized` are never
  retried, and each re-enqueue waits 2 s, doubling up to 30 s. Before, any error after any `Progress`
  was retried at once and without limit.
- `kmptoolkit-downloader`: an HTTP status in an error message is read only when stated as
  `HTTP <code>` or `status <code>` (and a stated status wins over the words "unauthorized" and
  "forbidden"): 404 and 410 are `NotFound`, 401 and 403 `Unauthorized`, 5xx `Server(code)`, any other
  status `Unknown`. A bare number in an id, URL or byte count is no longer taken for a status, and a
  stall is always `Timeout`. A message that does not state the status that way (for example
  `404 Not Found` or `HTTP response code: 403`) is now `Unknown`: retried on the group surface, and its
  partial file is kept. Phrase port errors as documented in `07-background-downloader.md`.
- `kmptoolkit-downloader`: the engine subscribes to a transfer's events before it calls
  `enqueueDownload` and drops what the subscription delivers before the enqueue (a replay of an earlier
  attempt). An event flow that completes without a terminal event fails the unit as
  `DownloadError.Unknown` at once instead of being waited out as a stall.
- `kmptoolkit-downloader`: stall detection is armed when the engine subscribes, so a transfer that never
  emits any event is declared stalled after `stallTimeout` instead of waiting forever. A transport that
  is legitimately silent (iOS waiting for connectivity) must re-emit its current `Progress`, or the
  host sets `stallTimeout = Duration.INFINITE`.
- `kmptoolkit-downloader`: `Downloader.cancelDownload(unit)` is synchronous: the transfer is cancelled
  and the state is `Idle` when it returns, so a request made right after starts a fresh transfer. A
  `BackgroundResourceDownloader` must report `isDownloadInProgress == false` after its `cancelDownload`
  and must not replay a finished transfer's terminal event after a new `enqueueDownload`.
  `cancelDownload(group)` also cancels a per-unit `ensureAvailable` running for one of the group's
  units; a call whose last commit has already succeeded is not cancelled and publishes `Completed`.
- `kmptoolkit-downloader`: a `relativePath` that is empty or normalizes to nothing, contains NUL,
  escapes the base directory, or points at `tmp`, `tmp/expect`, `tmp/expect-staged`,
  `tmp/kmptoolkit-internal`, `tmp/staging-...` or the unit's own temp files now fails the unit
  before any transfer with `DownloadFailedException(DownloadError.Unknown)` whose cause is
  `InvalidDownloadUnitException`; `isAvailable` is `false` and `pathOf` throws. These paths never
  worked or lay outside the documented layout (they wiped the base directory, files outside it, or
  other units' records). Other paths under `tmp/` still work and log a warning, and `tmp/trash/...`
  stays accepted.
- `kmptoolkit-location-testing`: `FakeLocationProvider.observeLocation()` delivers a fix equal to
  the previous one again (and a repeated `null`), as the real providers do; it used to drop it.
- `kmptoolkit-notification`: `post` can now return `Coalesced` for any notification, not only a
  progress update, when a `cancel` or a newer post of the same id overtook it (per `Notifier` instance);
  nothing is posted then. Before, `Coalesced` meant only a redundant progress frame, so a caller that
  treats the result of a non-progress post as `Posted` or an error now sees a new answer.
- `kmptoolkit-notification` and `kmptoolkit-scheduler` (Android): `Notifier.cancel`,
  `Notifier.cancelAll`, `AlarmScheduler.cancel` and `AlarmScheduler.cancelAll` no longer throw when
  the platform refuses (a `SecurityException` or `IllegalStateException`): the refusal is logged,
  the notification or alarm may stay, and `cancelAll` continues with the remaining ids.
- `kmptoolkit-uploader`: `UploadHandler.classify(payload, result)` is no longer abstract. It is now
  `open` and defaults to `defaultUploadClassification(result)`, so a new handler need not implement
  it; handlers written for 3.0 keep overriding it unchanged. This is the one intentional modifier
  change in the ABI dump, and it is binary and source compatible. The legacy
  `createWorkManagerUploadTransport` (global classifier) stays status-only.
- `kmptoolkit-uploader`: an `enqueue` whose caller is cancelled while its store write is in progress
  now completes that write: the item is queued and its wake armed. A caller cancelled before the
  write starts still writes nothing. `UploaderStore` states that a call may report its caller's
  cancellation before or after its write commits, or not at all.
- `kmptoolkit-uploader`: `InMemoryUploaderStore` never notices a cancelled caller, also when calls
  contend for its lock; before, a contended call could be refused before writing.
- `kmptoolkit-uploader`: `UploaderItem.lastError` is truncated to about 4096 characters.
- `kmptoolkit-uploader` (Android): a progress hook still running 2 s after the transfer is cancelled
  is no longer awaited (Android and iOS), so a hook that ignores cancellation cannot hold up the
  settlement; the answer is journaled before that wait. The server's status line and headers must
  arrive within twice `readTimeoutMillis` after the body is sent; a server that trickles them longer
  fails the attempt as a transport failure.
- `kmptoolkit-uploader` (Android): a 2xx or 3xx status the server sends before the request body is
  complete, and then closes the connection, is reported as `Completed(status)` with its response
  instead of a retryable transport failure that uploads the file again.
- `kmptoolkit-video-player-javafx`: a queued seek that a newer seek supersedes is skipped, so a
  burst of transport calls no longer keeps the JavaFX application thread busy for seconds.
- Docs: the `kmptoolkit-scheduler` platform notes describe the real iOS cap behaviour;
  `kmptoolkit-location` documents that iOS updates stop while the app is suspended and what background
  location needs; `kmptoolkit-language` documents that `onLanguageChanged` runs
  under the holder lock. Also corrected: the hijri getting-started imports, the `RELEASING.md`
  configuration-cache note, version-catalog comments and a stale Robolectric comment.
  Also documented: that `AlarmSchedulerConfig.alarmIntentScheme`, `alarmIdKey` and `alarmTypeKey`
  must stay stable across app versions (alarms armed under an earlier value cannot be cancelled or
  replaced); the per-id state of the downloader engine, the stable-id requirement, how to release
  abandoned units and what `DownloaderStorage.deleteTempFile` cleans up; the migration of 3.0.0 temp
  files; that a second `createBackgroundUploadTransport` call replaces the relaunch target and does
  not stop the first transport; the lifetime of factory-created activity trackers, of a pending
  permission request after cancellation and of the alarm handler provider; what the biometric prompt
  gate releases after an outcome; that the iOS audio player never deactivates `AVAudioSession` and
  when `AudioPlayer.release()` takes effect during a load; that the iOS video player leaves
  `AVAudioSession` active after `release()`; the iOS `hostViewController` retain cycle of
  `kmptoolkit-systembars` and one wake-lock controller per screen.
- Docs, later review: that a withdrawal or enqueue whose store write has started waits for that
  write whatever the caller's timeout (only the store bounds it), that `close()` does not wait for a
  running attempt, so a handler that ignores cancellation can see its item run again by the next
  engine, as after a process kill, and that `UploaderStore.markInFlight` should store the lease
  exactly; that a `kmptoolkit-uploader` `onSettled` runs at most once and only for an applied
  settlement, that there is one upload job per item, and what an unreadable journal entry waits for;
  that `DownloadUnit.tempExtension` is part of the temp file's name and must be the same for every
  instance of one id; that a desktop store file that cannot be parsed fails every operation and is
  never replaced; that `kmptoolkit-scheduler` `cancel` and `cancelAll` remove only alarms that have
  not fired yet, what a refused cancel leaves behind, and that `AlarmFailure.PlatformError.message`
  may be a library diagnostic; that `AlarmSchedulerConfig.alarmIdKey` and `alarmTypeKey` must stay
  stable across app versions; that an `ActivityAccess` must outlive the controllers built on it, and
  that a special-access permission request can return before the user leaves Settings when another
  window of the app is recreated; that logging sinks must not log through their own factory; and
  that `uninstall()` of the hardware-key policy leaves a window already composed with the policy it
  read.
- Internal: synchronization in `kmptoolkit-activity`, `kmptoolkit-audio-player`,
  `kmptoolkit-audio-recorder`, `kmptoolkit-flashlight`, `kmptoolkit-permission`,
  `kmptoolkit-scheduler`, `kmptoolkit-uploader`, `kmptoolkit-uploader-sqldelight` and
  `kmptoolkit-video-player` now uses `kotlinx.coroutines` tools (`CompletableDeferred`,
  `MutableStateFlow` compare-and-set) instead of `Atomic*` and `@Volatile` fields where the code
  allows it, and the places that keep a low-level primitive say why. No API or behavior change
  except where listed under Fixed.

### Fixed

- `kmptoolkit-activity`: `ActivitySubscription.cancel()` and `ActivityAccess.release()` are a strict
  stop on every thread: once they return, the listener is never called again, and they wait for a
  delivery already running on the main thread (cancelling from inside a listener never deadlocks). A
  second or concurrent `release()` no longer returns before the listeners are stopped, a listener
  added while `release()` runs is never called, and both calls drop the listener itself so a handle
  the caller keeps no longer pins what it captured. Before, a resume or replay racing a cancel from
  another thread could still reach the listener.
- `kmptoolkit-activity`: a subscription handle you keep no longer pins a released access, and a
  resume that was already in flight when `release()` ran no longer puts its activity back. A
  listener that throws during the immediate replay of `addOnActivityResumedListener` is no longer
  left subscribed without a handle (the exception still reaches the caller). With two windows of the
  app resumed at once (split screen, freeform), the access no longer reports no activity after the
  later window pauses; it answers with the window that is still resumed.
- `kmptoolkit-audio-player`: a cancelled middle prepare could let the next load (or unload's engine
  release) start while an earlier load was still unwinding; an error reported right after prepared is no
  longer lost (`Error` wins over `Ready`); an Android error that arrives after a load was cancelled no
  longer flashes `Error`; iOS end-of-item notifications already in flight no longer mark a newly loaded
  source `Completed`.
- `kmptoolkit-audio-player`: an Android callback of the previous source's `MediaPlayer` that arrives
  late no longer fails or completes the source that replaced it. On iOS, a failed or cancelled
  `prepare` releases its `AVPlayer`, item and end-of-item observer at once instead of holding them
  until the next load, unload or release.
- `kmptoolkit-audio-player`: `seekForward` and `seekBackward` saturate (clamp to the end or the
  start) instead of overflowing, and no longer rewind a source whose length is not known yet.
  `play()` after a seek onto the end starts over like `replay()`. `Playing` and `Paused` pick up a
  length the platform reports after playback started and never reset it to `0`; a length once known
  is kept by `play`, `stop`, completion and a seek out of `Completed`, an absolute seek is clamped
  to it, and a `Ready` player picks up a length learned after the load at a seek.
  `setPlaybackSpeed(Float.NaN)` is ignored, infinities clamp to the range ends, the initial rate is
  clamped into the configured range, and on Android a playback rate the device refuses no longer
  escapes `play()` or `setPlaybackSpeed()` or leaves audio playing behind a stale state.
- `kmptoolkit-audio-player`: `prepare` on a released player reports one stable `Error` instead of a
  new one per call, so a consumer that retries on `Error` no longer loops forever. A load that the
  engine ends with a `CancellationException` (its own timeout) is reported as `PlayerState.Error`
  instead of being thrown into a caller that was not cancelled, and a blank `AudioSource.File` path
  is reported as `PlayerState.Error` instead of reaching the platform, where on iOS it would end the
  process. On Android, a skip past the end of a source whose length is not known yet no longer wraps
  around to an earlier position.
- `kmptoolkit-audio-player-testing`: `FakePlaybackEngine.advancePositionBy` saturates, moves the
  playhead in a source of unknown length (`durationMs = 0`) instead of pinning it to `0`, and
  neither it nor `advancePositionTo` produces a negative position; a load, failed or not, stops the
  previous source.
- `kmptoolkit-audio-recorder`: `release()` during an in-flight prepare no longer drives the engine from
  two threads or opens the microphone after release; a low-storage reading taken before `pause()` no
  longer ends the paused recording; meter samples no longer overlap stop and release; a throw from a
  platform call before the engine runs now yields `EngineFailure` instead of leaving the recorder in
  `Preparing`; a failed or cancelled prepare no longer deletes a file that already existed at an
  explicit `outputPath`.
- `kmptoolkit-audio-recorder`: a recorder released while its `prepare()` was still opening the file
  no longer deletes the finished recording of a newer recorder that reuses the same explicit
  `outputPath`; a prepare deletes the file only while it still owns the path. A file that already
  existed there is still never deleted.
- `kmptoolkit-audio-recorder`: every deletion of a session file is fenced by the in-process claim on
  its output path. A released recorder's finalization (a `cancel()` still running at `release()`,
  the cleanup after the system ends a prepared recording), a prepared recorder's `release()` or
  re-`prepare()` and a failed `start()` no longer delete a file that a newer recorder took over on
  the same explicit `outputPath`. A later `prepare()` on the same path that fails or is cancelled no
  longer takes the path away from a recorder that is still prepared or interrupted, and a takeover
  that succeeded is final even when another `prepare()` on the path was still running. Paths spelled
  differently (repeated separators, `.` and `..`, letter case) are recognised as the same path.
- `kmptoolkit-audio-recorder`: `cancel()` deletes the file even when the worker executor refuses
  work, instead of reporting success and leaving it on disk. `prepare()` on a recorder whose worker
  context refuses work reports `EngineFailure(PREPARE)` instead of throwing a
  `CancellationException` into an active caller. On iOS, a `directoryPath` that is a regular file is
  reported as `DirectoryNotWritable`, and a failed `prepareToRecord()` no longer deletes a file the
  library did not create. The free-space watchdog keeps polling every two seconds while recording
  when `durationUpdateInterval` is longer, instead of slowing down to the timer's interval.
- `kmptoolkit-audio-recorder-testing`: `FakeAudioRecorder.release()` from `Ready` records the
  discarded file in `deletedPaths`, only a scripted `EngineFailure` of `prepare` is recorded there,
  and the fake generates `/dir/name` for a `directory` with a trailing separator or the root
  directory instead of a path with `//`.
- `kmptoolkit-biometric` (Android): the prompt's lifecycle is one atomic state. Cancelling
  `authenticate` at any moment, from any thread, either stops the sheet from appearing or dismisses
  it, and no result is delivered after a cancel. Neither the prompt nor the caller's callback (so
  not the activity either) is retained once an outcome is delivered, so a rotation during a prompt
  no longer pins the old activity. `authenticate` no longer stays suspended when the activity saves
  its state between the prompt being posted and shown; it returns `BiometricResult.NoPromptHost`.
- `kmptoolkit-downloader`: a complete download whose commit failed for a reason other than its bytes
  (a full disk, an archive that would not extract) was deleted; it is now kept and the next
  `ensureAvailable` commits it without downloading again.
- `kmptoolkit-downloader`: a terminal event emitted while enqueueing (through a flow without replay)
  was lost, so the attempt stalled and a finished temp file could be deleted. A complete temp file is
  now committed instead of being re-downloaded or deleted after an `Error` or a stall, and an attach to
  a transfer that ended before the engine subscribed no longer hangs. A flow that completes on a
  leftover terminal event of an earlier transfer no longer leaves `ensureAvailable` waiting for a stall
  (forever with `stallTimeout = Duration.INFINITE`).
- `kmptoolkit-downloader`: an exception from a port the host implements (`enqueueDownload`,
  `isDownloadInProgress`, the event flow, `DownloadStateStore`) escaped `ensureAvailable` raw and left
  the group at `Downloading`; it now ends as a `DownloadFailedException` carrying the cause. A
  `DownloadNotifier` that throws is logged and no longer fails the download.
- `kmptoolkit-downloader`: `cancelDownload(group)`, `cancelDownload(unit)` and `cancelAllDownloads()`
  now end a running `ensureAvailable` with `DownloadCancelledException` at once, also while it waits
  out a retry backoff, between units of a group, or during a commit. Before, such a call carried on and
  re-enqueued a download the user had cancelled (including after logout). A cancel during a commit is
  reported as a cancel, not as a `Storage` error with an error notification, and no longer deletes the
  temp file under a commit in flight; a late `Progress` can no longer bring a cancelled group back to
  `Downloading`.
- `kmptoolkit-downloader`: the group loop and the per-unit surface no longer transfer and commit the
  same unit at the same time, a group call no longer downloads again a unit the per-unit surface
  committed meanwhile, and a redundant per-unit `ensureAvailable` no longer overwrites `Completed` with
  `Available`. A group whose last unit was committed by the per-unit surface now ends as `Completed`
  (not `Downloading` with its notification posted), also when the cancel arrives after the last commit.
- `kmptoolkit-downloader`: a late transfer of an engine whose unit another engine over the same
  directory, or the platform downloader, had already committed no longer leaves its complete temp
  file on disk; it is deleted.
- `kmptoolkit-downloader`: `cancelDownload(unit)` and `cancelDownload(group)` also remove the
  archive extraction directory an interrupted commit left behind (Android and iOS), but not while a
  commit of that unit is running; the directory is then reclaimed by the next cancel, commit or temp
  file delete, including after a process kill. The recursive delete no longer holds the process-wide
  commit lock registry, so other units' commits are not stalled. Cancelling a unit the engine has
  never tracked neither makes it track the unit nor deletes the temp data of a request that starts
  at that moment.
- `kmptoolkit-downloader`: unit ids containing `/`, NUL or an over-long name no longer collide with
  other units' files, escape `tmp/` or fail with `ENAMETOOLONG`: they are stored under a hashed name
  in `tmp/kmptoolkit-internal/`. Their 3.0.0 temp files are migrated on first use, with a move that
  never replaces an existing destination and only for files that existed before the first 4.0.0 use
  of the base directory (recorded by a marker file), so a resource another unit later commits at
  such a path is never moved. Ids that are plain file names keep their exact paths, and a
  `relativePath` equal to the unit's own 3.0.0 temp path is rejected.
- `kmptoolkit-downloader`: case variants of one id (`Model`, `model`) no longer commit or detach a
  staging tree concurrently on a case-insensitive volume, and `DownloaderStorageConfig` rejects `.`
  and `..` as `baseDirectoryName` (`IllegalArgumentException`), which would have placed the storage
  outside the platform's storage root.
- `kmptoolkit-downloader`: `markTempFileComplete` is idempotent when two callers race (the loser
  returns normally instead of throwing), `tempFileState` no longer answers `None` for an instant
  while a finished transfer is being marked complete, and `deleteTempFile` and `getResourceSize` no
  longer throw `AssertionError` (in test JVMs) when two threads clean up at once.
- `kmptoolkit-downloader`: `cancelDownload(unit)` no longer skips the removal of a leftover archive
  staging tree because other units are committing or cancelling at that moment. A
  `cancelDownload(unit)` racing a request of a never-tracked unit ends the request with
  `DownloadCancelledException` instead of `DownloadFailedException(Storage)`, and
  `cancelAllDownloads` no longer returns while a request it cancelled is still starting its
  transfer: on return no unit or group shows `Downloading` and the port holds none of the cancelled
  transfers.
- `kmptoolkit-downloader`: the error-message classifier no longer takes quadratic time on a long run
  of whitespace after "status" or "http", and a negative or overflowing failure count in the host's
  `DownloadStateStore` no longer turns the three-attempt limit into endless retries. A `Progress`
  fraction outside 0..1 from a `BackgroundResourceDownloader` no longer reaches the state flows or
  `DownloadNotifier.showProgress`: NaN and infinity are ignored and other values clamped, and an
  infinite fraction no longer stops later progress from counting toward the retry limit.
- `kmptoolkit-downloader` (iOS): archives written by a streaming ZIP writer (entries with a data
  descriptor, as `java.util.zip.ZipOutputStream` and most server libraries produce) are extracted
  completely; before, those entries were written empty and the rest of the archive was dropped
  without an error. A file name that merely contains `..` (`release..notes.txt`) is extracted
  instead of skipped, and a full disk during extraction fails the commit instead of leaving a
  truncated file. On Android, an entry named like `a/../inner.txt` is extracted as `inner.txt`
  instead of failing with `FileNotFoundException`.
- `kmptoolkit-downloader`: moving an archive's single root directory up no longer loses files when
  the root holds an entry of its own name or one named like an empty top-level directory (iOS
  deleted them, Android left them one level too deep), and iOS now moves the root up when a file
  sits beside it, as Android always did. A `SqliteDatabase` row-count check whose table name is an
  SQL keyword or contains spaces, or whose meta key contains an apostrophe, no longer reports a
  valid database as corrupt.
- `kmptoolkit-downloader`: on a case-insensitive volume, reserved `tmp/` names and per-unit commit
  locks fold case with the full Unicode mapping, so spellings such as `ſtaging-x`, `STRASSE` and
  `straße`, or `ẞ`, `ß` and `ss`, are no longer told apart.
- `kmptoolkit-hardware-keys`: the dialog-window key policy stays in force while any
  `DialogWindowHardwareKeyEffect` in that window is composed, even when the one that decorated the
  window leaves composition first.
- `kmptoolkit-hardware-keys` (Android): a dialog window whose key-policy effect was never disposed
  is no longer pinned by a global map.
- `kmptoolkit-hardware-keys` (Android): the policy runs once per key in a dialog window however
  other libraries decorate and undecorate its callback around the effect, and an effect entering
  after another library put back an older callback is served again. With a replaced policy, the most
  recently composed effect's policy decides and leaves with it, and the effect leaves a window whose
  callback was cleared alone instead of throwing. No unhandled-key listener entry is left on the
  view after each composition outside a dialog: one platform listener per view is shared and removed
  by the last effect.
- `kmptoolkit-language`: `isRightToLeft` and `AppLanguage(code)` read the script only from the
  BCP-47 script position, so `ar-u-nu-latn` is right-to-left and `en-u-nu-arab` left-to-right. A
  code written with an underscore (`ar_EG`) is applied as that locale (`applyLanguageGlobally`,
  `localizedContext`, `AppLocale`) and matched by the catalog; it used to be laid out right-to-left
  under the root locale.
- `kmptoolkit-language`: `createAppLanguageCatalog` copies `supported`, so mutating the caller's
  list no longer changes `catalog.supported` while lookups kept the original, and
  `createAppLanguageCatalog(emptyList())` with the default `fallback` throws the documented
  `IllegalArgumentException` instead of `NoSuchElementException`.
- `kmptoolkit-location`: on Android, `observeLocation()` sends the cached fix before registering its
  listeners, so a live fix is never overtaken by an older cached one; on iOS,
  `withSystemServicesPrompt` keeps at most one alert request pending.
- `kmptoolkit-location` (Android): `observeLocation()` removes the already-registered provider
  listener when a later provider registration fails.
- `kmptoolkit-location`: on Android API 24-29 the app no longer crashes with `AbstractMethodError`
  when a location provider is switched on or off, or reports a status, while `observeLocation()` is
  collected or `getCurrentLocation()` waits for a fix (present since 1.0.0).
- `kmptoolkit-location`: on Android an app holding only `ACCESS_COARSE_LOCATION` gets fixes from the
  network provider; on Android 10 and lower the GPS provider's refusal used to make
  `getCurrentLocation()` return `null` and `observeLocation()` emit `null` and end (present since
  1.0.0).
- `kmptoolkit-location`: on Android `getCurrentLocation()` answers with a cached fix held by any
  enabled provider (the freshest one, judged by the fix's monotonic age) instead of waiting out
  `singleFixTimeoutMillis` and returning `null` when the GPS provider is on without a fix, and the
  first value of `observeLocation()` is the cached fix that is youngest by the device's monotonic
  clock; after a wall-clock correction it could be an older fix stamped with a later time.
  `observeLocation()` starts on `null`, not on a stale cached fix, when every tracked provider is
  switched off.
- `kmptoolkit-location`: `observeLocation()` is conflated, so a collector that was busy ends on the
  newest position instead of a stale one.
- `kmptoolkit-logging`: a sink's `CancellationException` is rethrown only after every sink has been
  offered the event.
- `kmptoolkit-logging`: a log sink that throws an `AssertionError`, a `NotImplementedError`
  (`TODO()`) or, on Android, a `LinkageError` no longer crashes the caller or starves the sinks
  after it; fatal errors (`StackOverflowError`, `OutOfMemoryError`) still propagate. The logger
  never clears the caller's interrupt status: a thread interrupted when it logs stays interrupted,
  also when a sink consumed the interrupt and rethrew it wrapped, and a sink's bare
  `InterruptedException` has the flag set again after every sink had the event, also when a later
  sink's `Error` propagates (JVM and Android).
- `kmptoolkit-logging`: `Logger.logTimed` logs its timing line when the block leaves the enclosing
  function with a non-local `return`; that line used to be lost. `logTimed` is inline, so the fix
  reaches a call site when it is recompiled.
- `kmptoolkit-logging-overlay`: an expanded row no longer carries over to the unrelated record that
  reuses its id after `clear()`. `LogOverlayState.asLogSink()` keeps the record, with a placeholder
  for the stack trace, when the throwable cannot render itself, and no longer throws
  `StackOverflowError` for a throwable with a very deep cause chain, including a chain of exceptions
  that compare equal (it records the first 64 causes). Records written concurrently carry elapsed
  stamps that never decrease along the list, and `LogOverlayPanel` scrolls to a record that arrives
  while the list shows its top.
- `kmptoolkit-notification`: a progress frame becomes the coalescing baseline only after the platform
  accepted the post, so retrying the same progress after a failed post is posted instead of returning
  `Coalesced` (Android and iOS). A `cancel` is ordered against in-flight posts, so it is no longer
  followed by a post it should have cancelled, and a post (progress or not) overtaken by a newer post
  for the same id, or by a `cancel`, is dropped.
  On iOS, an add rejected because authorization was revoked after the check returns `PermissionDenied`
  instead of `Failed`.
- `kmptoolkit-notification`: progress coalescing no longer trusts a frame that was never shown. When
  posts of one id overlap and fail, a retry is not judged redundant against such a frame, a failed
  newer frame no longer drops an older frame still being posted, a frame that gave up because a
  newer one overtook it is neither remembered as shown nor revived when the newer one fails, and two
  iOS frames refused by the notification center leave no baseline. Baselines of ids that went quiet,
  bookkeeping of unfinished frames and the 2.x sweep cache are released over time instead of growing
  with every distinct id. On Android, a refused legacy sweep no longer turns a shown post into
  `Failed`, and a refused or dropped frame no longer changes where the frame on the tray opens the
  app.
- `kmptoolkit-notification` (Android): the tap target of a frame is written only after the platform
  has accepted it, whatever order concurrent posts of one id were built in, so a frame that is
  dropped (overtaken by a newer or a terminal frame) or refused no longer changes where the
  notification already on the tray opens the app, and the progress baseline is the frame that last
  reached the tray. `Notifier.cancel` and `cancelAll` also order against a `post` that is still
  checking the notification permission: that post answers `Coalesced` instead of showing a cancelled
  notification afterwards. On iOS, a post cancelled while the notification center was answering no
  longer lets an older frame's progress suppress the next update.
- `kmptoolkit-notification` and `kmptoolkit-scheduler` (Android): ids that differ only in unpaired
  surrogates (equal hash codes included) shared `PendingIntent` keys or the alarm data URI; they are
  now distinct. Keys of other ids are unchanged, and an alarm armed by 3.0.x for an id with an
  unpaired surrogate is still replaced by `schedule` and removed by `cancel`.
- `kmptoolkit-permission`: `PermissionRequestFlow` no longer stays in `Requesting` after the caller is
  cancelled (it goes back to `Idle`, and the next `refresh()` reads the real choice), and a stale
  refresh or start result no longer overwrites newer state. A special-access
  request from a background dispatcher no longer returns early while the Settings screen is open, a
  request cancelled before its dialog is posted no longer shows the dialog, and `observe` subscribes to
  resolved requests before its first status read on any dispatcher, so it no longer misses a request
  that resolves as collection starts. A pending request whose activity finished is abandoned (also when
  the next activity resumes before the finished one is destroyed), so it no longer blocks later
  requests. The iOS "when in use" location request no longer waits forever when no prompt appears.
- `kmptoolkit-permission`: `PermissionRequestFlow.reset()`, `rationaleDismissed()` and
  `settingsDeclined()` are atomic and a request's outcome is published with a compare-and-set, so
  concurrent calls can no longer overwrite a running request or start a second one. On Android, a
  request queued behind one that was cancelled while its system dialog was still up waits (at most
  30 seconds) for that dialog to be answered and then shows its own; if the stale dialog is still up
  after the wait, it fails like a refused launch (before, it returned the unchanged status at once
  with nothing shown).
- `kmptoolkit-permission`: `PermissionRequestFlow` no longer lets a stale `refresh()` overwrite the
  state of a `start()` that began and was cancelled while it was reading, and it returns to `Idle`
  when the controller's `request` throws instead of staying `Requesting` for good (the exception
  still reaches the caller).
- `kmptoolkit-permission` (Android): the default dialog host no longer keeps an activity the system
  destroyed (to recreate it later) while its dialog is up (the answer still reaches the request
  through the recreated activity), and it drops the registration of every activity a request was
  shown from when it ends, including a covered activity and an answer parked in a recreated one. The
  answer to a dialog that was up when the process died no longer resolves the first request made
  after the app is restored. Another activity of the app that opens and finishes while a permission
  dialog is up no longer ends the request, and the activity the dialog came from finishing behind
  another one now ends it instead of blocking the host.
- `kmptoolkit-permission` (Android): `request(permissions)` no longer shows the same Android
  permission twice when two entries stand for it on the running API level (a Bluetooth scan below
  API 31 is location) and the user refuses; it waits for an activity at most once per call. A role
  dialog interrupted by its activity finishing is no longer recorded as the user's refusal (two
  interruptions no longer read as `PermanentlyDenied`), and an entry whose permission string was
  refused for good through another entry (`PhotoLibrary` and `AudioLibrary` below API 33, `Calendar`
  and `CalendarWriteOnly`) now reads `PermanentlyDenied` instead of asking again and showing
  nothing; `observe` of such an entry re-reads after that request instead of at the next resume.
- `kmptoolkit-permission` (Android): a flag the storage cannot read, write or remove is reported to
  the logger (a warning once per flag) instead of being swallowed, and still treated as not set. A
  platform call that throws while reading a runtime permission (the notification switch below API
  33, the device-policy, rationale or protection-level lookup) no longer escapes `check`, `request`
  or `observe`; it reads as the status the platform cannot contradict (notifications off, not
  restricted, rationale unknown, unknown permission) and is logged once.
- `kmptoolkit-permission` (Android): a request made right after another one was answered (from a
  caller on `Dispatchers.Main.immediate` such as `viewModelScope`, in the same coroutine or in one
  batch) now shows its dialog, role or device-admin screen instead of reporting that it could not be
  shown, and a special-access request made that way no longer returns before the user has left for
  Settings and come back. The controller waits (up to a second, once per call) for an activity of
  the app to be resumed before it puts system UI on screen, so in a backgrounded app a request can
  now take up to a second to be reported as not shown.
- `kmptoolkit-scheduler` (iOS): `schedule` no longer reports `Exact` for a request iOS would silently
  discard past its 64-pending-notification cap; with 64 other requests pending it returns
  `Failed(PlatformError)` and adds nothing (re-scheduling a pending id still succeeds). The check and
  the add run under one process-wide lock, and `cancel` and `cancelAll` take the same lock, so a cancel
  can no longer be overtaken by an in-flight schedule.
- `kmptoolkit-scheduler` (Android): `AlarmScheduler.schedule` reports any `RuntimeException` from
  `AlarmManager` as `Failed`, a replacement the platform refuses leaves the armed alarm exactly as
  it was, `cancelAll` copies its ids first, and a `schedule` call cancelled while waiting for the
  platform lock is cancelled instead of returning `Failed`.
- `kmptoolkit-scheduler` (Android): an id keeps up to four `PendingIntent` slots, and every
  superseded one is cancelled by the next successful `schedule`, so a replacement the platform
  refuses never rewrites the content of an alarm that stays armed after an earlier replacement's old
  alarm could not be cancelled. When every slot of an id is occupied by alarms whose cancel was
  refused, `schedule` answers `Failed(PlatformError)` and leaves the armed alarm untouched, and
  `cancel(id)` frees the slots.
- `kmptoolkit-storage`: on Android, the secure store caches its key per alias for the whole process and
  drops a key the platform rejects. A keystore fault no longer makes it delete its alias and every
  stored secret on a transient fault (API 33+) or on any key lookup after the first in the process;
  the delete-and-regenerate recovery runs only on the first key resolution, where on API 24-32 a
  keystore fault still looks like an unrecoverable key. A transient fault neither drops the cached key
  nor re-resolves it. A read reports such a fault, including a transient decrypt failure, as
  `Unavailable` (before, a decrypt failure was `Undecryptable` and the value was reported as lost), and
  a write reports a transient cipher fault as `OperationFailed`; stored values are kept.
  `DeviceIdProvider.current()` no longer replaces the stored id when the store is only
  temporarily unavailable.
- `kmptoolkit-storage`: `JvmKeyValueStorage.clear()` no longer deletes the in-flight temporary file
  of another store in the same directory whose file name starts with this store's file name.
- `kmptoolkit-storage`: desktop key-value stores whose names a case-insensitive volume treats as one
  file (letter case, Unicode form, `ß` and `ss`, Greek sigma forms, `ẞ`) share one lock, so they no
  longer lose each other's writes on macOS and Windows.
- `kmptoolkit-storage`: `DeviceIdProvider` no longer waits for an unrelated store: a stored id is
  read without a lock, and only creating an id is serialized. On Android, a plain store value ending
  in a line break no longer comes back with trailing spaces after the process restarts (the file now
  holds one U+E000 after such a value; a value already damaged by 3.0.0 is returned as it is).
- `kmptoolkit-systembars`: `release()` is atomic with concurrent pushes (ids are never reused),
  icon-style samples never overlap, and a new `onSampled` lambda no longer restarts sampling.
- `kmptoolkit-systembars` (Android): `Context`-based `createSystemBarsController` and
  `createScreenWakeLockController` share one activity tracker per `Application`, so creating and
  releasing controllers no longer leaves a lifecycle callback behind each. A wake-lock controller
  subscribes to resumes only while it has a flag to apply, and releasing it also clears
  `FLAG_KEEP_SCREEN_ON` from an earlier window of the app that the hold had put it on.
- `kmptoolkit-systembars` (Android): releasing a screen wake lock clears `FLAG_KEEP_SCREEN_ON` from
  every window the hold put it on at once, including an earlier window and one still resumed beside
  another (split screen), and a hold taken while two windows are already resumed flags both. A lock
  released by one controller no longer clears the flag while another controller still holds it on
  the same window. A released controller never writes to the window again, queued writes included.
- `kmptoolkit-systembars-testing`: `RecordingSystemBarsController` records no platform write after
  `release()`, matching the real controller; `config` still follows later writes.
- `kmptoolkit-uploader`: an upload whose answer arrived but whose settlement was lost no longer uploads
  again. The Android and iOS handler transports write the completed outcome (status, headers, capped
  body) to a small file before settling and delete it once the engine has the answer; a worker restart,
  an iOS relaunch or a re-hand after a lease expiry replays that file through `UploadGateway.complete`
  instead of re-uploading. The file is deleted on `cancel` and after 7 days, an orphan sweep runs when
  the transport is created, and an entry of an unknown format version is ignored. No public API change.
  The journal keeps the body only up to the handler's `maxResponseBodyBytes` (on iOS, after a brief
  window in which the whole captured body is on disk) and replays at most once per item. The response
  body now rests briefly on disk, in no-backup storage on Android and a backup-excluded Application
  Support directory (`NSFileProtectionCompleteUntilFirstUserAuthentication`) on iOS; see
  `docs/kmptoolkit-uploader/05-platform-notes.md`. The legacy `createWorkManagerUploadTransport` is
  unchanged.
- `kmptoolkit-uploader`: further settlement and transport fixes.
  - Android: the classic `UploaderUploadWorker` no longer loses an upload's outcome when the app's
    `classify` throws, when the store refuses the settle, or when WorkManager stops the job right after
    the server answered; a persistent fault no longer re-uploads the file every lease.
  - A failing worker-side `prepareUpload` now spends retry budget like the drain's own, and one item
    failing outside its handler no longer aborts the drain pass for the items behind it.
  - Android: a blocked or stalled body write is dropped by a watchdog on job cancellation or when the
    read timeout passes without body progress. The clock starts when the body starts, so a slow connect
    keeps its own connect timeout. The response read stops at the read timeout and keeps the bytes read
    so far, flagged `isBodyTruncated`; a `maxResponseBodyBytes` getter that throws falls back to the
    default limit instead of reading as a store failure.
  - iOS: a buffered completion arriving while a re-hand writes its body no longer lets the hand-off
    create a task on an invalidated session, and the drained callback runs once. A replacement
    background session opens only after the previous session of the same item reported itself invalid,
    and cancelling the item meanwhile withdraws the hand-off.
- `kmptoolkit-uploader`: engine hardening. `enqueue` arms the drain trigger and the platform wake
  even when its caller is cancelled after the row committed; `awaitDrained` returns `true` for an
  empty queue with any timeout (zero included) and returns `false` at the timeout when the store
  keeps failing to read, instead of throwing; a `ConstraintProvider` that throws keeps only its own
  item waiting and no longer stops the pass for other handlers; a `Logger` that throws no longer
  stops the drain (the line is lost, the work is not); cancelling the engine from inside a handler
  stops the pass even over a store that never suspends.
- `kmptoolkit-uploader`: an engine whose owning scope is cancelled without `close()`, or that is
  already closed, is unregistered from `UploaderEngineRegistry` and never handed out, and
  `UploaderEngineRegistry.await` finds a registered engine with a zero wait.
  `RetryPolicy.maxDelayMillis = Long.MAX_VALUE` and `AttemptResult.Detached(Long.MAX_VALUE)` no
  longer overflow, and a lease written before a backwards wall-clock step no longer freezes its item
  and ordering channel for the whole jump.
- `kmptoolkit-uploader` (iOS): a session dropped without a task (a cancel of an item that is not
  uploading, a hand-off that fails before creating its task, an idle relaunch session) no longer
  leaves its progress forwarder suspended for the life of the process. A "finished events" signal
  that arrives before the relaunch completion handler is registered, and a second registration on
  the same session, no longer fall back to the 25 s safety timeout. A relaunch wake on a session
  that stays live no longer hands the OS completion handler back before that wake's events are
  delivered; each wake waits for its own signal. An early signal is remembered on a session the wake
  opens; on a session still live from an earlier wake it can land before the wake starts and is
  dropped, so that wake waits for the settlement or the 25 s timeout, as before.
- `kmptoolkit-uploader`: `cancel`, `cancelByTag` and an `enqueue(REPLACE)` whose caller is cancelled
  while the call runs (a cleared `viewModelScope` during a logout wipe, say) still stop the running
  attempt and cancel the upload of every item they removed; once begun, the removal and its side
  effects complete together. An item the drain had already read is no longer attempted after such a
  call returns, and a plain handler's attempt running for a withdrawn item is cancelled (no attempt
  spent) instead of holding up the queue. An upload withdrawn while it was being handed off is
  cancelled right after its launch, also over a store that switches dispatchers (the SQLDelight
  one). An item that settled or was withdrawn while its handler prepared the upload is no longer
  uploaded.
- `kmptoolkit-uploader`: an attempt cancelled by a withdrawal or by `close()` records nothing when
  its handler answers the cancellation with `Retry`, `Park` or `Drop`. A `Success` is always
  recorded, even when `close()` lands while the delivered item's row is being removed, so the next
  engine does not run the effect again. A `Detached` answer given just as `close()` lands is
  recorded under its lease (unless the item was withdrawn): the next engine waits for it and then
  re-hands it with `wasDetached = true`, instead of running it at once as a first attempt. After
  `close()`, an engine whose `prepareUpload` ignored the cancellation, or whose claim finished after
  `close()` returned, no longer launches the upload; the claim is released, but only if the row
  still carries that exact lease, so the late release of a closed engine never resets a claim a
  replacement engine made on the same item (which let the item upload twice). A `close()` while a
  claim was being written no longer leaves the item in flight for a whole lease.
- `kmptoolkit-uploader`: a `Logger` that throws (a `CancellationException` or anything else) no
  longer breaks `enqueue`, `close` or the drain, nor the Android and iOS transports, wake schedulers
  or the outcome journal. A `ConstraintProvider` whose flow fails when collected no longer reaches
  the scope's uncaught-exception handler; its items are still checked on every pass. An exception
  whose `message` getter throws no longer stops a failed attempt from being recorded.
- `kmptoolkit-uploader`: a drain pass that fails (for example on a locked database) is retried after
  a growing delay (from `minAlarmDelay`, at most `heartbeatInterval`) instead of waiting for the
  heartbeat, and an attempt that fails outside its handler backs off instead of repeating every
  `minAlarmDelay`. An effect whose confirming delete failed is not executed again by the same
  process; only the delete is retried. A retry with a zero backoff is no longer re-run inside the
  same drain pass, and a store whose `getById` disagrees with `getAllActive` no longer makes the
  drain re-read the queue in a loop (the item is skipped and logged).
- `kmptoolkit-uploader`: gates and leases are compared without overflow at extreme clock readings,
  `ExponentialBackoffRetryPolicy` saturates at `maxDelayMillis` instead of wrapping to a zero delay
  for a very large `baseDelayMillis`, ordering channels of two handler types whose type and key
  happen to concatenate alike no longer block each other, and a `CancellationException` thrown by
  `decodePayload` parks the item instead of retrying it forever (real cancellation still
  propagates).
- `kmptoolkit-uploader` (Android): with `createWorkManagerUploadHandlerTransport`, a retry handed
  off while the item's previous job was still finishing is no longer dropped. `WorkManager` still
  reported that job running, so the hand-off was ignored and the item waited in flight until its
  lease expired. The running job now uploads such a retry itself before it returns, and a job that
  has already finished is replaced by a fresh one. A second job for the same item (WorkManager
  reports a stopped job finished while its transfer or settlement still runs) waits for the first
  instead of uploading the file again. The legacy `createWorkManagerUploadTransport` is unchanged.
- `kmptoolkit-uploader` (Android): an upload's journaled answer is deleted only after its settlement
  is committed and carries the attempt it answers, so a store failure, a cancellation thrown by the
  store, a stop of the job or a process death during the settlement no longer makes the file upload
  again, and a leftover answer of an attempt already settled no longer replaces the next upload. An
  answer whose journal entry cannot be read back, or reads back damaged or expired, is settled from
  memory instead of being treated as handled; an unreadable entry at the start of a job is waited
  for while the job has run fewer than 3 times. A status the server sent before WorkManager stopped
  the job during the response body is kept and settled by the re-run, and the classic worker's
  settlement write is no longer cut off after `engineWait`. The first answers journaled on a fresh
  install no longer go unprotected when two items finish at once, and a blocking `onUploadProgress`
  no longer delays other items' settlements.
- `kmptoolkit-uploader`: `onSettled` no longer runs for a park or failure that a newer settlement
  had already superseded, runs once when two settlements of one item race, and still runs for a
  delivery withdrawn mid-settlement. A damaged outcome-journal file too large to be a journal entry
  is deleted instead of failing every attempt of its item.
- `kmptoolkit-uploader` (Android): multipart field and file names are escaped (`"`, CR, LF) as
  browsers do, and CR and LF are removed from a part's content type (also on iOS). A directory named
  as an upload source is refused before the server is contacted, a `304` (and 1xx, 204, 205) is
  never flagged as a truncated body, a redirect whose headers declare an empty body is not flagged
  `isBodyTruncated`, and a 401 or 407 whose body the stack could not deliver is flagged truncated
  instead of reported as empty. An upload whose source file fails to read mid-body is dropped
  without completing the request; before, the server could receive the truncated body as a complete
  request. A server that sends a status line and then never finishes its headers fails the attempt
  as a transport failure instead of being taken as its answer.
- `kmptoolkit-uploader` (iOS): an upload whose connection broke after the server's status arrived
  (the body was cut short, or a timeout fired while it arrived) now reports that status with
  `isBodyTruncated = true`, as on Android, instead of a transport failure, so an accepted file is no
  longer uploaded again. An item whose id is not a plain file name (it contains `/`, for instance,
  or is very long) now uploads; before, writing its temporary body failed on every attempt.
- `kmptoolkit-uploader`: a worker stopped while `prepareUpload` ran is no longer charged a failed
  attempt, whatever kind of store is used.
- `kmptoolkit-uploader`: a `cancel` whose store delete fails leaves an item that is still queued,
  together with its running attempt and upload, untouched, and throws; calling it again withdraws
  the item. A `REPLACE` enqueue stops and cancels the superseded item before it arms the wake, so a
  `WakeScheduler` that throws (against its contract) no longer leaves that upload running.
- `kmptoolkit-uploader-sqldelight`: `UploaderStorage.close()` called on the database thread throws
  instead of deadlocking, and a second `close()` is always a no-op (also on iOS, where a thread id can
  be reused). The transaction-await deadlock and the close order are documented.
- `kmptoolkit-uploader-sqldelight`: `createUploaderStorage` (iOS) closes a driver that was opened
  but failed its first probe (a corrupt file, a failed migration) before it throws
  `UploaderStorageException`, and `UploaderStorage.close()` releases the database thread even when
  closing the driver throws.
- `kmptoolkit-uploader-sqldelight`: using a closed storage fails with `UploaderStorageException`,
  never with a `CancellationException`, and the store keeps a row within its 1 MiB limit when a
  failure text is written after the insert (the text is cut to fit).
- `kmptoolkit-uploader-testing`: `FakeUploader` is thread-safe and its result hook may call back into
  the fake.
- `kmptoolkit-uploader-testing`: `MutableUploaderClock` and `RecordingWakeScheduler` are safe to use
  from several threads.
- `kmptoolkit-video-player`: the Android engine no longer lets a position refresh posted before an
  off-thread `seekTo` or `pause` undo it, and the iOS engine no longer clears a newer seek's target
  when an older seek to the same position is interrupted.
- `kmptoolkit-video-player`: a `prepare` no longer starts a third load while the first is still
  unwinding when a waiting prepare is superseded and then cancelled, and no longer calls
  `engine.release()` after `dispose()` when its caller is cancelled right after `release()`. On
  Android, a position read made right after `seekTo` or `pause` from another thread no longer
  returns the pre-call position while a player refresh is in progress.
- `kmptoolkit-video-player`: a length once known is kept by `play`, `stop`, `replay`, completion and
  the `RepeatMode.One` restart instead of falling back to `0` when the platform briefly reports
  none, an absolute seek is clamped to it, and a `Ready` player picks up a length learned after the
  load at a seek. A duration the platform reports after playback started replaces the `0` of "not
  known yet" in `Playing` and `Paused`, and a later `0` never overwrites it. `seekForward` and
  `seekBackward` on a source of unknown length skip relative to the playhead instead of rewinding to
  `0`, `play()` with the playhead on the end of the source starts over from `0`, and a stall
  reported after the end is not shown as buffering. The playback rate a player starts with is
  clamped into the configured range.
- `kmptoolkit-video-player`: the next `prepare` always frees the previous source first, including
  one that failed during playback, and a failure, stall or picture size the engine reports for a
  source being dropped can no longer become the next `prepare`'s outcome. `release()` disposes the
  engine and resets to `Idle` even when the engine's `release()` throws, `unload()` cannot leave the
  next `prepare` waiting forever, and a setting the engine refuses at the end of `prepare` ends in
  `Error` instead of leaving the player `Preparing`. `media3PlayerOrNull()` is `null` from the
  moment `release()` has returned, also while a load is still unwinding.
- `kmptoolkit-video-player`: an end-of-source report that arrives just after a seek away from the
  end no longer marks the player `Completed`, and with `RepeatMode.One` a completion while paused
  rewinds without starting playback. A `stateFlow` consumer on an immediate dispatcher that pauses,
  seeks, unloads or releases from inside an update no longer leaves a running position poll, a stale
  playhead or a stale stall behind.
- `kmptoolkit-video-player` (Android, Media3): the engine no longer calls its listener after
  `release()` returned, even for an event already queued behind a busy main looper; a failure or
  stall it reports after a load succeeded but before `prepare` publishes `Ready` is no longer lost
  (the player settles on `Error`, or shows buffering with `Ready`), and it ignores a playback rate
  that is not finite and positive.
- `kmptoolkit-video-player-compose`: `VideoSeekBar` releases its handle when the bar becomes inactive
  while a seek the player dropped was pending.
- `kmptoolkit-video-player-compose`: `rememberVideoPlayer` and `VideoPlayer(source = ...)` release
  their player when the composition that created it is discarded before it was applied (for example
  a dropped lazy-list prefetch), not only when it leaves the composition. `VideoPlayer(source = ...,
  autoPlay = true)` no longer starts playing when the source finishes loading while the app is in
  the background (with `pauseOnBackground`).
- `kmptoolkit-video-player-compose`: `VideoPlayerSurface` no longer throws from layout for a picture
  of an extreme shape (for example 1:10000); its measured sizes are capped at 32 766 px.
  `VideoSeekBar` refuses a NaN accessibility progress instead of throwing, and the default speed
  button offers only speeds inside the player's configured range, so it no longer dead-ends below
  the default speeds' maximum.
- `kmptoolkit-video-player-javafx`: the engine's `isJavaFxMediaAvailable()` and first `prepare()` no
  longer stall for 10 s and report the runtime unavailable for the rest of the process when called on
  the JavaFX thread (a busy thread is not remembered as unavailable, a runtime whose thread check
  fails stays unavailable instead of throwing), `prepare()` after the toolkit has exited fails with
  `RuntimeUnavailable` within the ready timeout, and the frame pulse stops for audio-only sources and
  once a paused picture has settled.
- `kmptoolkit-video-player-javafx`: a load fails at once, and `isJavaFxMediaAvailable()` answers
  `false`, when `javafx.media` is not on the classpath (also when called on the JavaFX thread) or
  after the toolkit has exited (the host's last window closed and its implicit exit, or a dead
  JavaFX thread, took it down), instead of waiting out the ready timeout. A silent heartbeat counts
  as an exit only while implicit exit is on and never while that thread runs the engine's own work,
  such as building the first player on a cold start, so a busy thread no longer fails a load. A
  player released just as its looping or ending source reaches the end no longer makes JavaFX throw
  a `NullPointerException` on its application thread.
- `kmptoolkit-video-player-javafx` and `kmptoolkit-video-player-vlcj`: a playback rate that is not
  finite and positive and a NaN volume are ignored, as in the Media3 engine (the VLC engine no
  longer throws on a NaN volume), and a `VideoSource.Asset` whose class loader returns a `file:` URL
  that is not percent-encoded (a space, a non-ASCII character or `%` in the path) plays instead of
  failing with `URISyntaxException` or `IllegalArgumentException`.
- `kmptoolkit-video-player-testing`: `FakeVideoPlaybackEngine.advancePositionBy` saturates instead
  of wrapping around, and the `releaseCount` documentation names the release on a re-prepare.
- `kmptoolkit-video-player-vlcj`: the engine no longer overwrites a seek target with libvlc's pre-seek
  clock, so quick repeated seeks step from the target.
- `kmptoolkit-video-player-vlcj`: a player dropped without `release()` while a source was loaded
  frees its native media player when garbage-collected, not only the libvlc instance, and libvlc's
  callbacks can no longer be freed while the native player can still call them (a player that is
  still playing is not collectable; release it). Temporary copies of jar-packed assets are deleted
  explicitly instead of through `File.deleteOnExit()`, which grew a JDK-global set by one entry per
  load; a copy that cannot be deleted when its source closes (on Windows, while still held open) is
  retried by the shutdown hook, and disposing an engine while its own teardown claims the last open
  player no longer throws `NoSuchElementException`.
- `kmptoolkit-video-player-vlcj`: a seek made before playback began, or between `start()` and the
  first output, is held over stale clock readings and applied once output exists, and a seek made
  while a looping source restarts is applied once the restarted source has output, instead of being
  sent to libvlc before there is anything to seek in. The engine keeps the playhead where a source
  of unknown length ended instead of reporting `0`.
- `kmptoolkit-video-player-vlcj`: the engine no longer calls into libvlc while holding a lock its
  event callbacks need; libvlc 3 makes a seek wait for a running event callback, so a seek could
  hang the calling thread, and the player's release after it, for good. A restart made right after a
  source ended, from any thread, is queued behind VLCJ's own reset of the ended media, so it is no
  longer lost while the player reports `Playing`.
- `kmptoolkit-video-player-vlcj`: a speed outside libvlc's 1/32..32 plays at the nearest bound
  instead of handing libvlc a rate it does not play (the clock could stand still while the player
  reported `Playing`), and a seek target is capped so libvlc's microsecond conversion cannot
  overflow (a skip far past the end of a source of unknown length was ignored by libvlc).

### Known issues

- `kmptoolkit-downloader`: when two engines with separate storage instances over the same base directory request the same unit at almost the same time, one may start a second transfer after the first has finished but before it is committed. The resource is always committed whole, but a full-size partial temp file of that unit can stay in `tmp/` until `cancelDownload(unit)`. With a downloader that restarts from byte zero (`beginTempFile`), one caller can instead fail once with `DownloadError.Storage`; retrying succeeds. A single engine per directory is not affected. Fixed in 5.0.0.

## [3.0.0]

### Breaking

- `kmptoolkit-storage`: the API is now `suspend`. `KeyValueStorage.get`, `put`, `remove` and
  `clear`, `getStringOrNull`, every typed accessor (`getInt`, `putBoolean`, `getLongOr`, …) and
  `DeviceIdProvider.current()` are `suspend` functions, and each is main-safe: the store runs its
  own `SharedPreferences`, Keystore, `NSUserDefaults`, Keychain or file I/O on `Dispatchers.IO`.
  Call sites move into a coroutine; a custom `KeyValueStorage` implementation marks its four
  overrides `suspend`. `InMemoryKeyValueStorage` in `kmptoolkit-storage-testing` follows, so tests
  that use it run inside `runTest`. The module now depends on `kotlinx-coroutines-core`
  (as `implementation`; no coroutines type is in a public signature).

- `kmptoolkit-permission`: redesigned around one `PermissionController` for every grant an app asks
  for. The `Permission` enum, `PermissionHandler`, `SpecialPermission` and
  `SpecialPermissionHandler` are replaced by `PermissionController` and an open `Permission` base
  with three sealed families: `CommonPermission` (both platforms, neutral names),
  `AndroidPermission` (runtime permissions, special access, roles, device admins, and a raw
  `Runtime(name)`) and `IosPermission`. Android-only accesses no longer sit in common code.
  - `createPermissionHandler*` and `createSpecialPermissionHandler*` become one
    `createPermissionController(context, storage, activityAccess, host, systemScreenLauncher,
    config, logger)` on Android and `createPermissionController(options, logger)` on iOS.
    `PermissionConfig` becomes `AndroidPermissionConfig`; `AppDetailsScreen` and
    `SpecialPermissionScreen` become `PermissionScreen(permission)`;
    `Denied(shouldShowRationale)` becomes `Denied(explainFirst)`.
  - `PermissionRequestHost` loses the single-string `launch`; the list `launch` and a new
    `launchForResult` are both abstract.
  - Status semantics: approximate location (both platforms) and provisional notifications (iOS)
    are now `Limited`, not `Granted` (use `isUsable`); iOS restricted is `Restricted`, not
    `PermanentlyDenied`; an undeclared permission, a missing iOS usage description or
    `BluetoothScan` without `neverForLocation` is `Unavailable` (on iOS this replaces the app being
    terminated); notifications below API 33 report `areNotificationsEnabled()` instead of always
    `Granted`.
  - A special-access request now waits until the user is back in the app and returns the re-read
    status. Its default launcher is `callerTask`; a kiosk app passes `SeparateTask`.
  - Stored 2.x refusal flags keep their keys and are read unchanged.
  - `kmptoolkit-permission-testing`: `RecordingPermissionHandler` and
    `RecordingSpecialPermissionHandler` are replaced by `FakePermissionController`.
  - The module now depends on `kmptoolkit-core` (`api`) and `androidx.activity`.
  See `docs/kmptoolkit-permission/07-migrating-to-3.md`.
- `kmptoolkit-notification`: `createNotifier` takes a `PermissionController`. On Android,
  notifications are posted under the string id as the platform tag instead of untagged under its
  hash. `notificationIdOf` is removed: a foreground service names its `startForeground` number with
  `ForegroundNotificationId(id, platformId)`, which `buildForegroundNotification` takes and
  `createNotifier(…, foregroundIds)` registers, so `post` and `cancel` of that id update the
  service's notification in place. Until 4.0, `cancel(id)` and the first `post(id)` per process also
  remove the copy 2.x left under the old hashed number — see "Updating from 2.x" in the guide.
- `kmptoolkit-uploader`: the executor contract and the store SPI changed to close its races.
  `UploaderEngine.settle(id, claim, result)` takes the claim from the new `AttemptContext.claim`;
  `Failed` and `Park` from a superseded claim are ignored, `Delivered` and `Drop` apply from any
  claim. `UploaderItem` gains `claim`. In `UploaderStore`, `markInFlight` is a compare-and-set on
  the expected state and claim and returns `Boolean`; `recordFailure` always takes the expected
  state and claim plus a `FailureDisposition`; `park` is guarded the same way and returns
  `Boolean`; `insertReplace` returns the item it superseded and `deleteByTag` the items it removed.
  Every applied guarded write advances `claim` by one. Custom stores need a `claim` column — see
  `docs/kmptoolkit-uploader/07-custom-store.md`. `UploaderStoreContract` runs 46 checks.
- `kmptoolkit-uploader-sqldelight`: schema version 2 adds the `claim` column. Standalone storage
  migrates itself; a shared-driver consumer runs `uploaderDatabaseSchema.migrate(driver, 1, 2)`
  from a migration of their own.
- `kmptoolkit-audio-recorder`: a generated file name is now
  `<prefix>_<epochMillis>_<token>.<ext>`, with a 32-hex-character random token (see Fixed).
- `kmptoolkit-flashlight`: all `Flashlight` instances in a process share one blink loop, so any
  instance's `start` or `stop` drives the one torch (see Fixed).
- `kmptoolkit-activity`: an `addOnActivityResumedListener` subscription made off the main thread is
  told about the current activity by a post to the main thread, no longer synchronously on the
  caller's thread (see Fixed).
- `kmptoolkit-systembars`: on iOS, `setKeepScreenOn(false)` restores the idle-timer value the app
  had before the first hold instead of always writing `false`. The module now depends on
  `kmptoolkit-core` on iOS.

### Added

- `kmptoolkit-permission`: `PermissionStatus.Limited`, `Restricted` and `Unavailable`, `isUsable`,
  and flow states `Limited` and `Unavailable`; batch `request(Collection)` sharing one Android
  dialog; serialized requests; `observe` and `openSettings(permission)`;
  `ActivityResultPermissionRequestHost`, which needs no wiring and survives activity recreation.
  New entries — common: `PhotoLibrary`, `PhotoLibraryAdd`, `Contacts`, `Calendar`,
  `CalendarWriteOnly`, `MotionActivity`, `BluetoothAdvertise`; Android: `NearbyWifiDevices`,
  `LocalNetwork`, `BodySensors`, `BodySensorsBackground`, `Runtime(name)`, `Role` / `Role.Home`,
  `DeviceAdmin`, `AccessibilityService`; iOS: `Tracking`, `SpeechRecognition`, `Reminders`,
  `FocusStatus`, `IosPermissionOptions` (Provisional, CriticalAlert) and
  `presentLimitedPhotoLibraryPicker`.
- `kmptoolkit-core`: `SharedIdleTimer` (iOS, `@ToolkitInternalApi`), a reference-counted holder of
  `UIApplication.idleTimerDisabled` shared by the suite's modules.

### Changed

- The Android target of every module is built with the Android Gradle Plugin's Kotlin
  Multiplatform library plugin (`com.android.kotlin.multiplatform.library`) instead of
  `com.android.library`. Coordinates (`kmptoolkit-<module>-android`), dependencies and scopes are
  unchanged; the Android publication now has a single variant (Gradle module metadata names it
  `android*` instead of `release*` and adds `org.gradle.libraryelements=aar`).
- Dependency updates that reach a consumer's graph: Kotlin 2.4.20 → 2.4.21, Compose Multiplatform
  1.12.1 → 1.12.2 (Compose modules), SQLDelight 2.4.0 → 2.4.1 (`kmptoolkit-uploader-sqldelight`).
  OpenJFX 27 → 27.0.1 is `compileOnly` in `kmptoolkit-video-player-javafx`; apps using that engine
  should supply 27.0.1. `kmptoolkit-logging-overlay` pins Compose Multiplatform material3 to 1.9.0,
  the latest stable.
- Consumer minimums, now stated explicitly: Kotlin 2.4.21 for iOS consumers (Kotlin/Native
  libraries are not forward compatible) and Kotlin 2.4 for Android/JVM; iOS deployment target
  15.0; Android compileSdk 37 and Android Gradle Plugin 9.1.0 (required by androidx.core 1.19.1),
  minSdk 24; desktop JDK 21 — the `jvm` bytecode level is now pinned to 21 rather than inherited
  from the build JDK — and JDK 25 for `kmptoolkit-video-player-javafx`.
- Build: Gradle 9.8.2; Android host tests run with `testAndroidHostTest` (was
  `testDebugUnitTest`); the unused kotlinx-serialization and atomicfu catalog entries are removed.

### Fixed

- `kmptoolkit-storage`: concurrent first use of a `SecureKeyValueStorage` on Android could make
  stored values permanently unreadable. Looking the Keystore alias up and generating its key were
  two unordered calls, and generating under an existing alias replaces it, so two overlapping first
  uses — two coroutines, or two stores over the same `StorageConfig` — could each generate a key;
  values encrypted under the replaced one read back as `Undecryptable`, and a store left holding
  the replaced key kept writing under it until the process ended. Recovery from an unrecoverable
  key (a changed device lock) had the same race and could delete the fresh replacement key. Key
  resolution now runs under one process-wide `Mutex` and re-checks the Keystore inside it. Present
  since 1.0.0. A second *process* of the same app is still not ordered — see
  `docs/kmptoolkit-storage/05-platform-notes.md`.
- `kmptoolkit-storage`: concurrent first calls to `DeviceIdProvider.current()` could each generate
  and return a different id while only one was persisted. The read-generate-write now runs under a
  process-wide `Mutex`, so every caller gets the stored id.
- `kmptoolkit-storage`: on iOS, two concurrent first `put`s of the same key in the secure store made
  one of them fail with `OperationFailed` (`errSecDuplicateItem`). The losing write now updates the
  item instead.
- `kmptoolkit-permission`: Android `check` was documented as never suspending, but it suspends
  since the storage became `suspend`. `InstallPackages` below API 26 reported the device-wide
  "Unknown sources" switch, `FullScreenNotifications` below API 34 reported granted without the
  manifest declaration, and `MediaManagement` below API 31 reported granted; all now read
  `Unavailable`. Requesting an iOS permission without its usage description terminated the app.
- `kmptoolkit-downloader`: two commits of the same unit no longer run at once — the group and
  per-unit surfaces, two engines over one storage directory, or a self-committing
  `BackgroundResourceDownloader` could overlap. On iOS the late commit could delete the resource
  just committed; on Android it failed with a spurious `DownloadError.Storage`; archive commits
  wiped each other's staging extraction. Commits are serialized per unit across the process, a
  commit that finds the unit already committed returns normally, and on iOS a file is moved into
  place with an atomic rename.
- `kmptoolkit-uploader`: a drain claim made from a stale read no longer revives an item a detached
  executor just parked or re-hands one under a fresh backoff gate, and a failure that spends the
  retry budget parks or drops in the same write, so no attempt goes out past `maxAttempts`. A late
  `settle(Park)` landing while the drain runs the item itself is no longer overwritten back to
  pending. An executor whose lease expired and whose item was re-handed can no longer return it to
  pending, spend an attempt or park it by reporting late, and a duplicate `Failed` after a re-claim
  in the same millisecond no longer spends a second attempt.
- `kmptoolkit-uploader`: an enqueue landing between the drain's empty read and its `cancelWake` no
  longer has its platform wake cancelled; the drain re-checks and re-arms.
- `kmptoolkit-uploader`: `cancelByTag` and `ConflictPolicy.REPLACE` now cancel the upload of every
  row they remove, including one enqueued and handed off while they ran. Before, it could reach the
  server after a logout wipe.
- `kmptoolkit-uploader`: on iOS, a hand-off no longer joins a background session that a relaunch
  opened only to drain events, or one whose upload had already completed. Either left the item in
  flight, uploading nothing, until its lease expired.
- `kmptoolkit-scheduler`: on Android, two overlapping `schedule` calls for one id no longer arm one
  call's time carrying the other call's content. Arming and cancelling are serialized process-wide.
- `kmptoolkit-audio-recorder`: two recorders preparing in the same millisecond, or after the clock
  stepped back, no longer share one generated path — the second recording overwrote the first, and
  a failed second `prepare()` deleted the first's file.
- `kmptoolkit-audio-recorder`: on iOS, one recorder's `release()` (or a second recorder's failed
  `prepare()`) no longer deactivates the shared `AVAudioSession` under another recorder that is
  still recording. Session holds are counted across the process.
- `kmptoolkit-video-player`, `kmptoolkit-video-player-javafx`, `kmptoolkit-video-player-vlcj`:
  transport calls reach ExoPlayer, AVPlayer, JavaFX and libVLC in the order they were made across
  threads. A `play()` from a background thread followed by a main-thread `pause()` could leave the
  video playing while `stateFlow` said `Paused`, and volume, speed or repeat could end on the older
  value. With VLCJ and `RepeatMode.One`, a `pause()` right after the restart at the end was dropped.
- `kmptoolkit-video-player-javafx`: after `seekTo`, the position no longer briefly jumps back to the
  old playhead. A playhead reading JavaFX took before the seek but delivered after it, because the FX
  thread was busy, overwrote the seek target, and a `seekForward()` or `seekBackward()` in that
  window stepped from the wrong position. The engine keeps the target until the seek has reached the
  FX thread.
- `kmptoolkit-systembars`, `kmptoolkit-video-player-compose`: on iOS, `ScreenWakeLockController`
  and playing video surfaces no longer undo each other's `UIApplication.idleTimerDisabled` — the
  screen could sleep mid-video, or the timer stay disabled for good. Both share
  `SharedIdleTimer`.
- `kmptoolkit-systembars`: `ScreenWakeLockController.setKeepScreenOn` lets the most recent call win
  on Android and iOS; a background `true` still queued for the main thread could land after the
  screen's `false`. On Android, a `SystemBarsController` change made from a background thread no
  longer overwrites a later main-thread change on the window.
- `kmptoolkit-activity`: the immediate replay to a listener added off the main thread now runs on
  the main thread, as documented, and a `release()` racing a new subscription can no longer leave
  that listener held.
- `kmptoolkit-notification`: on Android, two ids with equal `String.hashCode()` (for example `"Aa"`
  and `"BB"`) no longer replace or cancel each other, and their taps and buttons no longer share one
  `PendingIntent` carrying the other's extras. The channel cache is safe under concurrent `post`s.
- `kmptoolkit-language`: `AppLanguageHolder.setLanguage` is serialized across threads; two
  concurrent calls could leave the platform locale on one language while `languageFlow` and the
  persisted choice recorded the other. `onLanguageChanged` may itself call `setLanguage`.
- `kmptoolkit-flashlight`: a `stop()` on one `Flashlight` instance now ends a pattern another
  instance started; before, the torch kept blinking.
- `kmptoolkit-biometric`: the `launchEnrollment` throttle is one atomic check-and-stamp; two calls
  on two threads could both open a settings screen.
- `kmptoolkit-location-testing`: `FakeLocationProvider` is documented as single-threaded, like the
  suite's other doubles; only `emit` is safe from any thread.
- Release process: 2.2.1 added public API (four `SpecialPermission` entries) in a patch release,
  which semver reserves for a minor. `RELEASING.md` now checks that any new public symbol, including
  a new enum or sealed entry, ships in at least a minor.

## [2.2.1]

### Added

- `kmptoolkit-permission`: four `SpecialPermission` entries — `MEDIA_MANAGEMENT` (`MANAGE_MEDIA`,
  API 31+), `INSTALL_UNKNOWN_APPS` (`REQUEST_INSTALL_PACKAGES`; the device-wide "Unknown sources"
  switch below API 26), `FULL_SCREEN_INTENT` (`USE_FULL_SCREEN_INTENT`, API 34+) and
  `KEEP_PERMISSIONS_WHEN_UNUSED` (the exemption from removing an unused app's permissions, API 30+).
  Each is reported granted below the API level that introduces it, and is a no-op on iOS. An
  exhaustive `when` over `SpecialPermission` without an `else` needs the four new branches.

## [2.2.0]

### Breaking

- `kmptoolkit-audio-recorder`: a recording the system ends is no longer silent, which changes
  four promises of the API.
  - **`RecorderState` has a new case, `Interrupted`, and `RecorderError` a new case,
    `RecordingLost`.** The ABI dump only gains symbols, but an exhaustive `when` over either sealed
    type without an `else` stops compiling: add a branch (for `Interrupted`, usually the same
    handling as `Completed` plus the reason; for `RecordingLost`, offer the file or discard it).
  - **`RecorderError.EngineFailure` is only ever the answer to a call you made.** It used to be
    documented as the place a failure that happened on its own "surfaces at the next operation".
    That failure is now reported through `Interrupted` or `RecordingLost` while it happens, and
    `state` no longer stays `Recording` with `elapsed` still counting. Code that waited for a
    `stop()` failure to learn the microphone was gone now sees a state change first.
  - **`cancel()` is legal from a `Failed` that carries an output path** (a failed `stop()`, a lost
    recording) and deletes that file; it was illegal there. From a `Failed` without a path it is
    still illegal. `stop()` from `Interrupted` returns the interrupted file and leaves the state
    unchanged; `cancel()` from `Interrupted` deletes it.
  - **`IllegalState` can now come from a race with a system event, not only from a wiring bug.**
    While the system's event is being finalized, `state` still shows the old value and `start()`,
    `pause()` and `resume()` return `IllegalState` with it; `prepare()`, `stop()` and `cancel()`
    suspend (never blocking a thread) until the finalization lands and then decide again — so a
    `stop()` that waited for a finalization that *failed* returns `IllegalState` against
    `Failed(RecordingLost)`. Do not `error(...)` on `IllegalState` from a user's tap; read `state`.

- **`ToolkitInternalApi` moved to `kmptoolkit-core`.** The marker is now
  `io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi`; it is no longer declared in
  `kmptoolkit-video-player` (the old import stops compiling). Only code that opted in to the
  suite's internal API is affected — change the import. `kmptoolkit-video-player` exposes the new
  artifact as an `api` dependency, so no build file change is needed.

### Added

- `kmptoolkit-core`, a new **internal support artifact** (`io.github.jamal-wia:kmptoolkit-core`,
  Android, iOS and `jvm`, on the BOM). It holds `@ToolkitInternalApi` and the `StateMachineLock`
  that the players and the recorder serialize their state machines with, previously copied into
  `kmptoolkit-video-player` and `kmptoolkit-audio-player`. It is not meant to be depended on
  directly and carries no compatibility promise. Docs: `docs/kmptoolkit-core/`.
- `kmptoolkit-audio-recorder`: **a recording the system ends is reported while it happens.**
  - `RecorderState.Interrupted(recording, reason)`: the system ended the recording and the file
    is finalized and playable, with `elapsed` frozen at the moment it ended. `RecorderError.
    RecordingLost(reason, cause)`, carried by `Failed` with the file kept: it could not be
    finalized (an unfinalized M4A usually does not play, an AAC file usually does).
    `InterruptionReason`: `AudioSessionInterrupted` (iOS interruption, or suspension),
    `MicrophoneSilenced` (Android 10+, debounced about 400 ms, `elapsed` frozen where the
    silencing began; not detectable on API 24-28), `StorageLow`, `EngineDied(platformCode)`.
    Only the first event of a recording counts, and a `stop()` or `cancel()` that is already
    running always wins over an event.
  - A **free-space watchdog**: while recording, free space is polled at most every two seconds and
    a volume below the reserve (half of `minimumFreeSpaceBytes`, between 2 MiB and the minimum
    itself) ends the recording as `Interrupted(StorageLow)` while the file can still be closed;
    on Android `setMaxFileSize` is set from the free space at prepare as a backstop.
    `minimumFreeSpaceBytes = 0` switches both off. The poll interval counts per recording, not per
    resume. A size limit below 64 KiB is not passed to `MediaRecorder` (it rejects anything up to
    1 KiB); the limit is omitted and `prepare()` still fails only below the minimum.
  - `FakeAudioRecorder.simulateInterruption(reason)` and `simulateRecordingLost(reason, cause)`
    (`kmptoolkit-audio-recorder-testing`), and the fake follows the new transition rows.
  - Docs: the new section "When the system ends a recording" in
    `docs/kmptoolkit-audio-recorder/03-guide.md` and `05-platform-notes.md`.

### Changed

- `kmptoolkit-audio-player` and `kmptoolkit-video-player` use the shared `StateMachineLock`
  instead of a private copy each. No behaviour change.
- `kmptoolkit-audio-recorder`: every state transition now runs under that same lock and the slow
  finalize of a long file no longer holds it, so a system event, a tick and your own call cannot
  interleave. The public contract is unchanged: call the operations from one thread.
- `kmptoolkit-audio-recorder`: a `Job` in the `coroutineContext` given to `createAudioRecorder` is
  now ignored (see Fixed).

### Fixed

- `kmptoolkit-audio-recorder`: `release()` while `stop()` was finalizing the file drove the platform
  recorder a second time, from the caller's thread, concurrently with the first. The finalizer now
  owns the recorder until it is done. The recording a `stop()` returned in that case also reported a
  zero duration.
- `kmptoolkit-audio-recorder` (iOS): a recording interrupted by a call used to end as `Completed`
  with a duration that included the interruption; it is now `Interrupted`.
- `kmptoolkit-audio-recorder` (iOS): errors from `AVAudioSession.setCategory` / `setActive` were
  discarded and surfaced later as a misleading `START` failure; they now fail `prepare()` as
  `EngineFailure(PREPARE, cause)`.
- `kmptoolkit-audio-recorder` (iOS): `release()` only stopped the recorder when it reported
  `recording == true`, which an interrupted recorder does not; it now always stops it.
- `kmptoolkit-audio-recorder`: a late tick or level sample computed before a pause, stop or release
  could overwrite what that transition published; they are now published under the lock.

- A `Job` in the `coroutineContext` given to `createAudioPlayer`, `createVideoPlayer` or
  `createAudioRecorder` replaced the instance's own job: `release()` then cancelled the caller's job
  (a `viewModelScope`'s, say), and in the recorder a finalization racing `release()` was cancelled
  with it, skipping `engine.release()` — the microphone stayed held and every later call waited
  forever. The context's `Job` is now ignored; the rest of the context is used as before.
- `kmptoolkit-audio-recorder`: a `stop()` or system finalization could leave the recorder waiting
  forever if anything unexpected escaped it; all finalizations now go through one path that always
  ends. `release()` no longer touches the platform recorder while a finalization owns it, and the
  platform recorder is released on the worker, not under the lock.
- `kmptoolkit-audio-recorder`: the free-space poll restarted on every resume, so a user pausing and
  resuming more often than the poll interval was never checked; it now counts per recording.
- `kmptoolkit-audio-recorder`: a free-space size limit of up to 1 KiB made `setMaxFileSize` throw
  and surfaced as a misleading `EngineFailure(PREPARE)`; such a limit is no longer set.
- `kmptoolkit-audio-recorder` (Android, iOS): platform callbacks are delivered only to the listener
  they were installed for; replacing a listener no longer registers a second silence monitor or
  leaves a late callback reaching the new listener, and an old iOS recorder's late callback cannot
  end a newer recording.
- `kmptoolkit-audio-recorder-testing`: a scripted `stop()` failure now keeps the path on `Failed`,
  so `cancel()` deletes the file as with the real recorder.
- `kmptoolkit-core`: when the block of `StateMachineLock.exclusive` throws, a failure of a queued
  action no longer replaces it; it is attached as a suppressed exception.

## [2.1.0]

### Breaking

- `kmptoolkit-downloader`: the hash a download must have can now come from the backend, per
  download, instead of only from a constant on the unit. Three public signatures change.
  - **`DownloadUnit.sha256` is `Sha256?`**, not `String?`. Build the value with
    `Sha256.parse("...")` (throws for anything that is not 64 hex digits, either case) or
    `Sha256.parseOrNull(...)`.
  - **`DownloadUrlResolver.resolve(unit)` returns `ResolvedDownload`**, not `String`:
    `ResolvedDownload(url, expectedSha256 = null)`. Wrap the URL you returned before.
  - **`DownloaderStorage.beginTempFile(unit, expectedSha256)` is a new abstract member** with no
    default. A custom `DownloaderStorage` must implement it: record the hash, replace the temp
    file, throw `IllegalArgumentException` before any side effect when it contradicts
    `unit.sha256`, and check the recorded hash at `commitResource`.
  - **`FakeDownloaderStorage` (`kmptoolkit-downloader-testing`) is strict:**
    `markTempFileComplete` throws `IllegalStateException` for a unit that has had no
    `beginTempFile` since its last delete or commit, so a test of a downloader that forgot the
    call fails. It is deliberately stricter than the real storages. `commitResource` now also
    throws unless the unit's state is `Complete`, and consumes the temp file on success.
  - A `BackgroundResourceDownloader` should call `storage.beginTempFile(unit,
    resolved.expectedSha256)` whenever it starts writing from byte zero. It must not call it on a
    `206` resume — it deletes the partial file — and without the call only `DownloadUnit.sha256` is
    checked. On iOS it calls it before every task, including one resumed from `resumeData` (with
    the hash saved beside it). The decision table is in
    `docs/kmptoolkit-downloader/07-background-downloader.md`.
  - Imports: `Sha256` is in `io.github.jamal_wia.kmptoolkit.downloader`, `ResolvedDownload` in
    `io.github.jamal_wia.kmptoolkit.downloader.spi`.

### Added

- `kmptoolkit-downloader`: `Sha256`, a validated digest type with `parse` and `parseOrNull`.
- `kmptoolkit-downloader`: `ResolvedDownload`, whose `toString` leaves out the URL's query and
  fragment because those usually carry a signature, and masks any `user:password@` part.
- `kmptoolkit-downloader`: `DownloaderStorage.beginTempFile`. The expected hash is persisted next
  to the temp file (`tmp/expect/<id>.sha256`), survives process death, is checked at commit together with
  `DownloadUnit.sha256` before extraction, a database check or the move, and is dropped with the
  temp file. A record that exists but cannot be read fails as an integrity failure, never as "no
  check". A partial with no record resumes and is checked against `unit.sha256` only.
- `kmptoolkit-downloader-testing`: `FakeDownloaderStorage.beganWith`, `begunIds` and
  `failIntegrityFor`.

### Fixed

- `kmptoolkit-downloader` (iOS): committing a ZIP archive whose `relativePath` is nested (for example
  `archives/pages`) failed when the parent directory did not exist yet, because neither the move nor
  the copy fallback creates it. The parent is now created first, as Android already did.
- `kmptoolkit-downloader`: a malformed constant hash (a `DownloadUnit.sha256` getter that throws)
  is detected before the transfer, as `DownloadError.Unknown`, instead of after the whole download
  on every attempt. A transfer already running for that unit is cancelled; its temp file is kept.
- `kmptoolkit-downloader` (iOS): when moving a finished download into place failed and the copy
  fallback failed too, the temp file was deleted anyway, silently destroying the download. The
  copy's result is now checked: the temp file and its hash record stay and the commit throws.
- `kmptoolkit-downloader` (iOS): an I/O error while hashing a file is now reported as such instead
  of as a hash mismatch.

## [2.0.0]

### Breaking

- `kmptoolkit-downloader`: a partial temp file is no longer committed as the finished resource.
  Before, `ensureAvailable` treated any non-empty temp file as a download that had finished in the
  background, so a transfer cut short by process death, a reboot or a swipe-away was moved into
  place truncated, reported `Completed`, and stayed "available" for good. Worse, a second
  `ensureAvailable` while a transfer was still running (its first caller had left the screen)
  committed the file the transfer was still writing. Partial and complete are now separate states,
  and only a complete one is committed without a transfer; a partial one is attached to while its
  transfer runs and resumed otherwise.
  - **`DownloaderStorage`:** `isTempFileAvailable(unit): Boolean` is replaced by
    `tempFileState(unit): TempFileState` (`None`, `Partial`, `Complete`), and
    `markTempFileComplete(unit)` is new — an atomic rename to `tmp/<id>.<ext>.complete`.
    `commitResource` now commits only a complete temp file and throws otherwise. A custom
    `DownloaderStorage` must implement both new members and keep that rule.
  - **`BackgroundResourceDownloader` implementations** should call
    `storage.markTempFileComplete(unit)` once the last byte is written and the size checked against
    `Content-Length` / `Content-Range`, before emitting `FileReady` or committing on their own. The
    engine marks the file itself when it observes `FileReady`, so an implementation that does not
    keeps working while the app watches, but a transfer that finished while the process was dead is
    resumed instead of committed. Its resume asks for a range starting at the file's full size;
    treat the server's `416` with a matching `Content-Range` total as "already complete". See
    `docs/kmptoolkit-downloader/07-background-downloader.md`.
  - **A temp file left by 1.x is partial**, since 1.x never recorded completeness, and is resumed
    rather than committed on the first `ensureAvailable` after the upgrade.
  - **`DownloadError.Corrupted`** is a new subclass, so an exhaustive `when` needs a branch for it.
  - **`ResourceFormat.SqliteDatabase` failures** are now `DownloadError.Corrupted` after one fresh
    download, not `DownloadError.Storage` at once.
- `kmptoolkit-downloader-testing`: `FakeDownloaderStorage` implements the new members; what a
  transfer left behind is set through `FakeDownloaderStorage.tempFileStates`.
- `kmptoolkit-uploader`: `UploadTransport.cancelAll()` is replaced by `cancel(itemId)`. One transport
  is shared by every handler an app registers on it, so withdrawing one upload with `cancelAll()`
  also aborted the others' — and on Android it did not even stop the bytes of the one meant (see
  Fixed). There is no "cancel everything" replacement; withdraw by item or by tag through `Uploader`
  (see Added). A custom `UploadTransport` must implement `cancel(itemId)` for its own deliveries,
  as a no-op for an id it is not running.
- `kmptoolkit-uploader`: `Uploader` has two new members, `cancel` and `cancelByTag`, so a custom
  `Uploader` implementation or fake must implement them.
- `kmptoolkit-uploader-testing`: `RecordingUploadTransport.cancelAllCount` is replaced by `cancels`,
  the ids passed to `cancel` in order.

### Added

- `kmptoolkit-downloader`: `DownloadUnit.sha256`, an optional SHA-256 (64 hex digits, default
  `null`) that `commitResource` checks before anything reaches the final path — before the move,
  the extraction or the database check. It catches what completeness cannot: bytes damaged in
  transit, and a file stitched from two versions when the remote resource changed between an
  interrupted transfer and its resume. Hashing streams the file once, at commit.
- `kmptoolkit-downloader`: `ResourceIntegrityException`, thrown by `commitResource` (after it
  deletes the temp file) when the bytes fail a check. The engine answers it with one fresh download
  and then reports `DownloadError.Corrupted`; any other commit failure is still
  `DownloadError.Storage` at once, without spending a download.

- `kmptoolkit-uploader`: `Uploader.cancel(id)` withdraws one queued effect in any state. It deletes the
  row, then cancels that one upload on its `UploadHandler`'s transport. Other items are untouched,
  other handlers' uploads included. `Uploader.cancelByTag(tag)` does the same for every item of a tag
  and replaces `UploaderStore.deleteByTag` as the logout wipe, which removed rows but left their
  uploads running. A hand-off racing a withdrawal cancels its own upload once it sees the row gone
  after launching, so neither order lets a withdrawn item upload. Bytes the server already received
  cannot be recalled; the docs say so.
- `kmptoolkit-uploader`: an Android upload stops mid-body when it is cancelled.
  `createBackgroundUploadTransport` on iOS cancels an upload an earlier process started, reaching it
  through its session identifier.
- `kmptoolkit-uploader-testing`: `FakeUploader.cancelled` and `FakeUploader.cancelledByTag` record
  withdrawals.

### Fixed

- `kmptoolkit-uploader`: a cancelled Android upload no longer reaches the server. The multipart write
  is blocking and never checked its job, so cancelling a running `WorkManager` job sent the whole body
  and discarded only the outcome. The item, still owed, was then uploaded a second time after its
  lease. The write now checks its job before every chunk. A cancelled transfer drops the connection
  without closing the chunked body, so the server never receives a complete request.
- `kmptoolkit-uploader`: `ConflictPolicy.REPLACE` cancels the superseded item's running upload instead
  of letting it finish next to the new one.
- `kmptoolkit-uploader`: the iOS transport no longer risks creating an upload task on a session that a
  concurrent cancellation has just invalidated, an Objective-C exception. The check and the task
  creation now happen under the same lock.
- `kmptoolkit-downloader`: a `ResourceFormat.SqliteDatabase` check now rejects bytes that are not a
  database. It only opened the file, and SQLite reads the header lazily, so garbage opened fine and
  was committed whenever the unit named no row-count table. The check now reads the schema.

## [1.9.0]

### Added

- `kmptoolkit-audio-recorder`: `AudioRecorder.level`, a `StateFlow<Float>` with the live peak input
  loudness, `0f` to `1f`, and `AudioRecorder.levelSamples`, a `Flow<Float>` of every sample the
  meter takes, for a messenger-style waveform. Use `level` for a pulsing indicator and
  `levelSamples` for a waveform: `level` is a `StateFlow`, so it conflates equal consecutive values
  and in silence emits nothing, while `levelSamples` keeps delivering the repeated `0f`, one per
  interval. The scale is linear in decibels between `AudioRecorderConfig.levelFloorDbfs` (`0f`) and
  full scale (`1f`), so quiet speech is visible, and each value is the loudest input since the
  previous one. It is not smoothed.
  - **Measured only while `Recording` and collected.** A recorder whose `level` and `levelSamples`
    nobody collects does no metering work, and the two share one meter when both are collected.
    `level` is `0f` in every other state, and as soon as the last collector leaves. Pause, stop,
    cancel, and release reset it at once, `levelSamples` emits nothing while paused, and nothing is
    published after `release()`. `levelSamples` is hot and not replayed, and a collector more than
    64 samples behind loses the oldest.
  - **New settings:** `AudioRecorderConfig.levelUpdateInterval` (default 50 ms) and `levelFloorDbfs`
    (default `-50`), with `DEFAULT_LEVEL_UPDATE_INTERVAL` and `DEFAULT_LEVEL_FLOOR_DBFS`. They are
    appended after `minimumFreeSpaceBytes`, so existing positional calls keep compiling. There is no
    on/off flag: collecting `level` or `levelSamples` is the switch.
  - **Platforms:** Android reads `MediaRecorder.getMaxAmplitude()`; iOS enables `AVAudioRecorder`
    metering in `prepare()` and reads the loudest `peakPowerForChannel`. Both are peaks, so the same
    voice draws the same bar. See `docs/kmptoolkit-audio-recorder/05-platform-notes.md`.
- `kmptoolkit-audio-recorder-testing`: `FakeAudioRecorder.level`, `FakeAudioRecorder.levelSamples`
  and `FakeAudioRecorder.emitLevel`, which sets the level and emits a sample (repeats included)
  while the fake is `Recording` and is ignored otherwise. The level returns to `0f` on every
  transition out of `Recording`, without emitting a sample. `levelSamples` is hot, as on the real
  recorder.

`AudioRecorder` gains two members: a class implementing it outside this library (rather than using
`FakeAudioRecorder`) must add `level` and `levelSamples`. Code compiled against 1.8.x must be
recompiled, because adding parameters to the data class `AudioRecorderConfig` changes the JVM
signatures of its constructor and `copy`; source code needs no change.

### Changed

- **`kmptoolkit-video-player-javafx` now requires OpenJFX 27 and JDK 25+ in the consuming app.**
  OpenJFX 27 is compiled with `--release 25`, so it cannot load on an older JDK. The artifact still
  declares OpenJFX `compileOnly`, so nothing changes in its POM; update the `javafx-*` jars you add
  yourself, and the JDK your app runs on. See
  `docs/kmptoolkit-video-player-javafx/02-getting-started.md`.
- Dependency updates that reach a consumer's resolved graph (old to new): Kotlin 2.4.10 to 2.4.20,
  Compose Multiplatform 1.11.1 to 1.12.1 (the Compose modules), AndroidX Core KTX 1.19.0 to 1.19.1
  (`kmptoolkit-hardware-keys`, `-notification`, `-permission`, `-systembars`), `androidx.media`
  1.7.0 to 1.8.0 (`kmptoolkit-notification`), WorkManager 2.11.2 to 2.12.0 (`kmptoolkit-uploader`),
  AndroidX SQLite 2.7.0 to 2.7.1 (`kmptoolkit-downloader`, iOS), SQLDelight 2.3.2 to 2.4.0
  (`kmptoolkit-uploader-sqldelight`). `androidx.biometric` stays at 1.2.0-alpha05.
- Compiling with Kotlin 2.4.20 adds a JVM no-argument constructor to the config classes whose
  parameters all have defaults and include a `Duration`: `AudioRecorderConfig`,
  `BiometricGateOptions`, `NotificationConfig`, `UploadTransportConfig`, `UploaderConfig` and
  `WorkManagerWakeConfig`. It is additive: Java callers can now write `new AudioRecorderConfig()`,
  and no existing signature changed.
- `kmptoolkit-uploader-sqldelight`: the generated `KmpToolkitUploaderDatabase.Companion` gains
  `allTableNames()`, added by SQLDelight 2.4.0 to every generated database. The class was already
  public API of this module; nothing existing changed.

## [1.8.0] - 2026-09-23

### Added

- `kmptoolkit-permission`: `Permission.BLUETOOTH_SCAN` — discovering nearby Bluetooth devices, with
  `check`, `request` and `observe` like every other entry. Its fold onto `PermissionStatus`:
  - **Android 12 (API 31) and later:** `BLUETOOTH_SCAN` alone. The manifest must declare it with
    `android:usesPermissionFlags="neverForLocation"`; without that flag Android withholds scan results
    from an app that lacks fine location, so the entry reads `NotDetermined`, a request shows nothing
    and records nothing, and the handler logs one warning naming the attribute. It never asks for
    location on these API levels.
  - **Below API 31:** scan results need location, so the entry *is* `LOCATION` — the same status, the
    location dialog on a request, and a refusal remembered as a refusal of `LOCATION`. It does not
    report `Granted` merely because there is no Bluetooth runtime grant there.
  - **iOS:** the same `CBManager` authorization as `BLUETOOTH_CONNECT`; a request of either updates an
    observation of the other.

  This reverses a documented decision: `05-platform-notes.md` listed Bluetooth scanning among the
  permissions with no mapping. **An exhaustive `when` over `Permission` needs the new entry**; the
  change is binary-compatible. See `docs/kmptoolkit-permission/05-platform-notes.md` for the manifest
  declarations, and the preconditions a status cannot report (Bluetooth and, below API 31, location
  services switched on).

## [1.7.1] - 2026-09-22

### Fixed

- `kmptoolkit-video-player` (iOS): a seek could be undone for a moment. `AVPlayer` finishes a seek
  asynchronously and answers its old `currentTime()` until then, and any refresh in that window —
  `play()` right after the rewind from `Completed`, or a position-poll tick after `seekTo` — read
  that old position back. `play()` from `Completed` could therefore report `Playing` at the end of the
  source instead of at 0, and a seek bar could jump back briefly after a seek. The seek target is now
  reported until `AVPlayer` has completed the seek. No API change.

## [1.7.0] - 2026-09-22

### Added

- `kmptoolkit-video-player` — a headless `VideoPlayer` for shared code, with the contract of
  `kmptoolkit-audio-player` (`prepare` suspends and never throws on failure, a newer `prepare`
  replaces an older one, transport calls outside a playable state are ignored, `release` is
  idempotent and final) plus what a video needs: `volumeFlow`/`isMutedFlow`, `RepeatMode`,
  `isBufferingFlow`, `bufferedPositionFlow` and `videoSizeFlow`. Sources are `Asset`, `File` and
  `Remote` with optional HTTP headers and a `RemoteFormat` hint (`Auto`, `Progressive`, `Hls` — the
  last for an HLS URL without `.m3u8`, which Android cannot recognise on its own); they are plain
  value classes, and `Remote.toString()` redacts header values. Every call is safe from any thread:
  calls, the position poll and the engine's events are serialized, so none overwrites a state
  another just wrote. `VideoPlayer` is implemented by the library only, enforced with
  `@SubclassOptInRequired(ToolkitInheritanceApi::class)`. One state machine in common code drives a
  `VideoPlaybackEngine`: Media3 ExoPlayer (with HLS) on Android and `AVPlayer` on iOS. The engine SPI
  is public for a consumer's own engine; its `release()` frees the loaded source, and its
  `dispose()` (a no-op by default) frees what the engine keeps across sources, called once from
  `VideoPlayer.release()`. Also publishes
  `jvm` so shared UI compiles for desktop; the desktop engine is a separate artifact. Media3 merges
  `ACCESS_NETWORK_STATE` and `WAKE_LOCK` into the consuming app's manifest; `INTERNET` stays the
  app's to declare.
- `kmptoolkit-video-player-testing` — `FakeVideoPlaybackEngine`, a scriptable engine for testing
  code that consumes `VideoPlayer` without a device or a video file.
- `kmptoolkit-video-player-compose` — `VideoPlayerSurface` (scale modes `Fit`/`Fill`/`Crop`,
  keep-screen-on while playing) on Android, iOS and desktop, and `VideoPlayer` with ready-made
  controls — tap to toggle, auto-hide, pause when the host goes to the background — whose every part
  can be replaced: a `controls` slot over `VideoControlsScope` (used freely; implementing it is
  opt-in with the core's `@ToolkitInheritanceApi`, as it may grow), public building blocks
  (`PlayPauseButton`, `VideoSeekBar`, `VideoTimeText`, `MuteButton`, `SpeedButton`,
  `FullscreenButton`, …), and plain `VideoControlsColors` / `VideoControlsDimensions` /
  `VideoControlsLabels` objects. No user-facing text: accessibility labels come from the app.
  `rememberVideoPlayer` creates, prepares and releases a player; `LocalVideoPlayerFactory` lets a
  desktop app choose its engine once at the root.
- `kmptoolkit-video-player-vlcj` — a JVM-only desktop engine on VLCJ: any format VLC plays, frames
  rendered into memory for the Compose surface; one libvlc instance per player, kept across sources
  and freed by `release()`. VLCJ is GPL-3.0 and needs VLC 3.x installed (or
  bundled) for the JVM's CPU architecture; `isVlcAvailable()` checks without crashing.
- `kmptoolkit-video-player-javafx` — a JVM-only desktop engine on JavaFX Media: nothing to install
  beyond the OpenJFX jars the app adds per OS (GPL-2.0 + Classpath Exception), fewer formats, and a
  higher CPU cost because frames are captured by off-screen snapshots.
- `kmptoolkit.library.jvm` — a build convention for JVM-only modules.
- `kmptoolkit-activity`: `SystemScreenLauncher`, the one place that decides how a module opens a
  system screen and which task it lands in. Presets: `SystemScreenLauncher.SeparateTask` (a task of
  its own, `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_NEW_DOCUMENT`) and
  `SystemScreenLauncher.callerTask(activityAccess)` (your task, from the resumed activity, falling
  back to a separate task when there is none or when called off the main thread). A launcher of your own receives one
  `SystemScreenRequest` per logical request — every candidate intent, the application context and an
  open `SystemScreenKind` — and `startFirstResolvable` tries the candidates in order. See
  `docs/kmptoolkit-activity/03-guide.md`.
- `kmptoolkit-location` (Android): `createLocationProviderWithLauncher(context, systemScreenLauncher,
  config, logger)`, whose `openLocationSettings()` hands the screen to the `SystemScreenLauncher` you
  pass — once per call, with its candidates and the new kind `LocationSettingsScreen`; `false` or a
  throwing launcher is logged as "could not open" and never reaches the caller. For an ordinary app,
  `createLocationProviderWithLauncher(context, SystemScreenLauncher.callerTask(activityAccess))` opens
  the screen on the app's own task, so Back returns to it. `createLocationProvider(context, config,
  logger)` keeps its signature (and stays the only function of that name, so
  `::createLocationProvider` still resolves) and opens the screen with `SeparateTask`. The module now
  depends on `kmptoolkit-activity` on Android. Binary- and source-compatible. See
  `docs/kmptoolkit-location/03-guide.md`.
- `kmptoolkit-permission` (Android): a choice of how Settings screens open, through
  `SystemScreenLauncher`. Two new factories take the launcher:
  `createSpecialPermissionHandlerWithLauncher(context, systemScreenLauncher, logger = NoopLogger)` and
  `createPermissionHandlerWithLauncher(context, host, storage, activityAccess, systemScreenLauncher,
  config = PermissionConfig(), logger = NoopLogger)`. They have names of their own, so the existing
  `createSpecialPermissionHandler` stays a single function and `::createSpecialPermissionHandler`
  still compiles as an untyped reference. For an ordinary app,
  `createSpecialPermissionHandlerWithLauncher(context, SystemScreenLauncher.callerTask(activityAccess))`
  opens the special-permission screens on the app's own task. New kinds
  `SpecialPermissionScreen(permission)` and `AppDetailsScreen`. The existing factories keep their
  signatures and defaults: `createSpecialPermissionHandler(context, logger)` uses `SeparateTask`, and
  both `createPermissionHandler` overloads use `callerTask` on their tracker. See
  `docs/kmptoolkit-permission/03-guide.md`.
- `kmptoolkit-biometric` (Android): `createBiometricGateWithLauncher(context, systemScreenLauncher,
  config, options, activityAccess)`, which takes a `SystemScreenLauncher` for `launchEnrollment()`
  and optionally the app's `ActivityAccess` to host the prompt; for an ordinary (non-kiosk) app,
  `SystemScreenLauncher.callerTask(activityAccess)` opens enrolment on the app's own task. And
  `createBiometricGate(context, activityAccess, config, options)`, which hosts the prompt through the
  app's tracker, its `isTracked` predicate honoured, and still opens enrolment with `SeparateTask`.
  `BiometricEnrollmentScreen` is the `SystemScreenKind` of the enrolment request. Each non-throttled
  `launchEnrollment()` calls the launcher once with one or more candidate screens; `false` or a
  throwing launcher is reported as `UNAVAILABLE`, and a throttled call never reaches it. A kiosk app
  opens its lock-task allowlist window from such a launcher — see
  `docs/kmptoolkit-biometric/03-guide.md`. The module now exposes `kmptoolkit-activity` as an `api`
  dependency on Android, and hosts its prompt through that module's activity tracker instead of a
  private copy of it.

### Changed

- `kmptoolkit-permission` (Android), behaviour of the existing factories:
  - Each different Settings screen now gets its own task and Recents card; 1.6.0 collapsed them into
    one Settings card. Opening the same screen again brings its task forward with the screen on top.
    The battery-optimisation dialog (`IGNORE_BATTERY_OPTIMIZATIONS`) gets its own task too, instead
    of joining the Settings task.
  - `requestViaSettings` tries a fallback screen when the device lacks the app's own page: exact
    alarms, overlay and write-settings the same action without the `package:` URI, all-files access
    `ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION`, and the battery-optimisation dialog
    `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`. Where 1.6.0 answered `false`, such a device now
    shows the permission's list.
  - `openAppSettings()`: a start that fails from the activity is no longer retried from the
    application context (the failures it could hit — no such screen, not exported — fail the same way
    there), and a `singleInstance` activity, or a call off the main thread, now opens the page in a
    task of its own.
  - Binary- and source-compatible: no existing signature changed.
- `kmptoolkit-location` and `kmptoolkit-biometric` (Android): as for permission, the location
  settings screen and the enrolment screen now get their own task and Recents card, and opening the
  same screen again brings its task forward with the screen on top.
- `kmptoolkit-biometric` (Android): `launchEnrollment()` of the existing factories now starts the
  screen from the application context, not from the resumed activity; on a multi-display device it
  may therefore open on the default display rather than the activity's.
- `kmptoolkit-biometric` (Android): any `Exception` thrown while starting the enrolment screen now
  maps to `BiometricEnrollmentLaunch.UNAVAILABLE`; up to 1.6.0 only `ActivityNotFoundException` and
  `SecurityException` did, and anything else crashed the caller.

### Fixed

- `kmptoolkit-audio-player`: the position poll could overwrite a state written at the same moment on
  another thread. A poll tick that had read `Playing` just before the platform reported the end (or
  just before `pause()`) wrote its stale `Playing` over `Completed` (or `Paused`), and the player then
  claimed to be playing until the next transport call. Every transition — transport calls, poll
  ticks and the engine's end/failure events — is now serialized inside the player, and a concurrent
  `release()` can no longer free the engine twice. No API change.
- `kmptoolkit-location` (Android): `openLocationSettings()` started Settings with bare
  `FLAG_ACTIVITY_NEW_TASK`, which joins any background Settings task (one opened from a deep link,
  say), so leaving the screen could land the user on a stale Settings page instead of the app.
  `createLocationProvider(context, config, logger)` now opens it with
  `SystemScreenLauncher.SeparateTask` (`NEW_TASK | NEW_DOCUMENT`, a task of its own). A screen that
  could not be opened is still only logged; `openLocationSettings()` never throws.
- `kmptoolkit-permission`: `SpecialPermissionHandler.requestViaSettings` started every Settings screen
  with a bare `FLAG_ACTIVITY_NEW_TASK`, which brings forward a Settings task left in the background
  (opened from a notification or a quick-settings long-press, say) and pushes the screen onto it, so
  Back landed on that stale Settings page instead of the app. The screens now open with
  `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_NEW_DOCUMENT`, in a task of their own. The same fix applies
  to `PermissionHandler.openAppSettings()` when it has no activity to start from; with one, it still
  opens from that activity with no task flags.
- `kmptoolkit-biometric`: `launchEnrollment()` on Android could land the user on an unrelated
  Settings page. It started the screen with `FLAG_ACTIVITY_NEW_TASK` alone, which reuses a Settings
  task left in the background (one opened from a deep link, say), so Back or the end of the wizard
  returned to that stale page instead of the app. The existing factories now open it with
  `SystemScreenLauncher.SeparateTask` (`FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_NEW_DOCUMENT`, from the
  application context), a task of its own, as the KDoc always promised. On a two-pane Settings (large
  screens) the management screen (`COMBINED_BIOMETRICS_SETTINGS`) started in a new task can still be
  handed to the Settings homepage — the enrolment wizard is not; if that matters and the app is not a
  kiosk, pass `SystemScreenLauncher.callerTask(activityAccess)` to `createBiometricGateWithLauncher`.
  The existing factories keep their signatures.

## [1.6.0] - 2026-09-16

### Added

- `kmptoolkit-hijri` — `HijriDate` and `LocalDate.toHijriDate()`, converting a civil date to the
  Umm al-Qura calendar. Android goes through `android.icu.util.IslamicCalendar` with the
  calculation type pinned to `ISLAMIC_UMALQURA` rather than left to the locale; iOS goes through
  `NSCalendar(NSCalendarIdentifierIslamicUmmAlQura)` rather than `Calendar.current`, so the
  answer does not follow the device's calendar setting. Both read in UTC, which is what keeps
  the conversion date-to-date. Desktop goes through the JDK's `java.time.chrono.HijrahDate`,
  which ships as Umm al-Qura and nothing else, so `jvm` is published too and a screen shared
  with a desktop build compiles. One contract object in `commonTest` is run by all three
  platform test classes, so the three readings of the tables are checked against each other.
  No test double is published — the function is pure.

## [1.5.0] - 2026-09-13

1.4.0 was never published; its changes ship in this release and are listed here.

### Added

- `kmptoolkit-hardware-keys`, a new Compose module: `DialogWindowHardwareKeyEffect()` keeps the app's
  hardware-key policy in force inside Compose dialog windows, bottom sheets and focusable popups on
  Android, where an Activity's `onKeyDown` never sees keys, and `DialogWindowHardwareKeyPolicy`
  registers that policy once for the process. A no-op on iOS; also publishes `jvm`, so shared dialog
  code compiles for desktop.
- `kmptoolkit-storage`: typed accessors — `getInt` / `getLong` / `getBoolean`, their `putInt` /
  `putLong` / `putBoolean` counterparts, and `getStringOr` / `getIntOr` / `getLongOr` / `getBooleanOr`
  with a default. One encoding for every caller (decimal strings, `"true"`/`"false"`); a stored
  value that does not parse is a `GET` failure rather than an absent key.
- `kmptoolkit-storage` and `kmptoolkit-storage-testing` also publish `jvm`, so shared code taking a
  `KeyValueStorage` compiles for desktop. `createKeyValueStorage(directory, config)` is a plain store
  in one properties file with atomic writes; there is no secure store on desktop.
- `kmptoolkit-permission`: `Permission.LOCATION`, `LOCATION_BACKGROUND`, `MEDIA_AUDIO` and
  `BLUETOOTH_CONNECT`, each with a stated fold onto `PermissionStatus` on both platforms. Location is
  requested as fine and coarse in one dialog, through a new multi-permission
  `PermissionRequestHost.launch(List, ...)` (default body: a one-element list goes to the single
  `launch`, anything larger is not launched). **An exhaustive `when` over `Permission` needs the new
  entries**; the change is binary-compatible. iOS apps linking the module link CoreLocation,
  CoreBluetooth and MediaPlayer — see `05-platform-notes.md` for the purpose strings.
- `kmptoolkit-permission`: `PermissionHandler.observe(permission)` — the status now and on every
  change, re-read on activity resume (Android), on becoming active (iOS) and after a request. The
  member has a default body emitting the current status once. `RecordingPermissionHandler` emits on
  every scripted change.
- `kmptoolkit-biometric`: `BiometricGateOptions` and a `createBiometricGate(context, config, options)`
  overload (and an iOS `createBiometricGate(config, options)`, where the options change nothing) —
  the weak sensor tier (`BiometricStrength.WEAK`, e.g. camera face unlock), one sensor attempt per
  call (`singleAttempt`: the first non-match ends the prompt with `Rejected`), and an enrolment
  throttle. New `BiometricGate` members with default bodies: `authenticate(prompt,
  requireExplicitConfirmation)` for a per-call confirming tap, and `launchEnrollment()`, which on
  Android opens the enrolment wizard or — for a user already enrolled, for whom the wizard closes
  itself — the biometrics management screen. `ScriptedBiometricGate` records both.
- `kmptoolkit-uploader`: `UploadHandler`, an `UploaderHandler` whose delivery is a multipart upload.
  `prepareUpload` runs at hand-off and again when the platform starts the upload, `classify` turns the
  raw outcome into a settlement with the payload at hand, and `onUploadProgress` / `onDelivered` /
  `onSettled` hooks run isolated. `UploadGateway` is how a transport prepares, reports progress and
  settles such an item. `UploadTransport.launch(itemId, isRehandOff, request)` has a default body.
- `kmptoolkit-uploader` (Android): `createWorkManagerUploadHandlerTransport` and `UploadHandlerWorker` —
  the WorkManager job stores only the item id, so no request or `Authorization` header is persisted in
  WorkManager's database, a re-run of a settled item uploads nothing, and progress is reported. The
  worker is open so an app can keep an earlier worker's class name for jobs already queued on devices.
- `kmptoolkit-uploader` (iOS): `createBackgroundUploadTransport` — one background `NSURLSession` per
  item that keeps uploading after the app is killed — and `BackgroundUploadRelaunch.handleEvents` for
  the app delegate's `handleEventsForBackgroundURLSession`.
- `kmptoolkit-uploader-testing`: `RecordingUploadTransport`.
- `kmptoolkit-audio-player`: `AudioPlayer.unload()` frees the loaded source's native handle but keeps
  the player usable, for a player that outlives the screens borrowing it — `release()` stays the
  permanent teardown. The member has a default body calling `stop()`, so the change is
  binary-compatible and an existing implementation keeps compiling — unless it already declares a
  `fun unload()` of its own, which then needs `override`. A decorator should forward it.
- `kmptoolkit-scheduler` (Android): a `createAlarmScheduler(context, handlerProvider, config)`
  overload. Handlers are looked up when an alarm fires instead of being handed over at creation, so a
  handler that needs the scheduler itself no longer forms a construction cycle in a DI container.
- `kmptoolkit-notification`: `NotificationOptions` and a `Notifier.post(id, notification, options)`
  overload — `alertOnce` (turn it off for a reminder that must sound on every re-post), a
  `dismissAction` sent when the notification is swiped away, the media layout's collapsed button row,
  and per-action icons. Android only; iOS ignores them. The new member has a default body calling the
  two-argument `post`, so existing implementations keep compiling (one that already declares a
  `post(String, LocalNotification, NotificationOptions)` of its own needs `override`); a decorator
  must forward it.
  `RecordingNotifier` records the options on `PostedNotification.options`.
- `kmptoolkit-notification` (Android): `notificationIdOf(id)`, `buildForegroundNotification(...)` and
  `NotificationChannels.ensure` / `delete`. A foreground service starts with a notification rendered
  exactly as `post` renders it — same buttons, same dismissal, same tap target — and later posts under
  the same id update it. Channels can be created at startup and retired. The module now depends on
  `androidx.media` (implementation scope) for the media layout.
- `kmptoolkit-location` (iOS): `LocationProvider.withSystemServicesPrompt()`. Its
  `promptToEnableService()` asks iOS to show its own "Turn On Location Services" alert and answers
  `PROMPTED`. `FakeLocationProvider` gains `servicePromptAnswer` and `promptCount`.
- `kmptoolkit-permission` (Android): a `createPermissionHandler(context, host, storage, activityAccess,
  ...)` overload, for an app that already owns an `ActivityAccess`. `kmptoolkit-activity` becomes an
  `api` dependency accordingly.
- Documentation: `kmptoolkit-location` explains why it stays off Google Play Services and gives a
  complete recipe for a `FusedLocationProviderClient` decorator, including the in-place "turn on
  location" dialog.

### Fixed

- `kmptoolkit-uploader` (iOS): `BackgroundTaskWakeScheduler.handleWake` calls `onDone` even when the
  drain throws, so iOS always hears that the background task finished.
- `kmptoolkit-permission` (Android): on Android 11+, backing out of the **first** permission dialog —
  back, or a tap outside it — returned `PermanentlyDenied`, and every later `request` skipped the
  dialog, although Android would still show it. The handler now also remembers whether the user ever
  refused through the dialog (a second key, `<prefix>.rationale.<PERMISSION>`), so a dismissal reads
  `NotDetermined`. A request whose answer arrives before the activity is resumed waits for it before
  reading the rationale, and no permanent verdict is drawn when there is no activity to ask.
  Behaviour changes that follow from it:
  - The asked flag is now written as `dialog-shown`. A flag an earlier version wrote (`true`) keeps
    being read as those versions read it, so a permission already recorded as permanently denied
    stays so; the fix applies once the user grants it, or on a fresh install.
  - A permission the user refused before the app ever asked — in system settings — or one missing
    from the manifest now reads `NotDetermined`, and `request` returns at once: without a dialog
    Android reports no rationale, exactly as for a dismissal.
  - `check` now writes the refusal flag the first time Android reports a rationale, once per
    permission.
- `kmptoolkit-audio-player`: a `prepare` that arrived while another was still loading broke both — on
  Android the first call never returned, on iOS it failed with an error that overwrote the second
  one's state. Loads are now serialized: the newer one cancels the older, waits for it to unwind, and
  owns the outcome; the replaced call returns normally.
- `kmptoolkit-audio-player` (iOS): the playback speed was not applied when playback started or
  resumed, because the rate was pushed only while `AVPlayer` already reported itself playing.
- `kmptoolkit-audio-player`: `play()` from `Completed` starts over from the beginning on both
  platforms, as `MediaPlayer` already did; `AVPlayer` used to sit at the end in a `Playing` state. The
  documentation said it resumed at the end.
- `kmptoolkit-audio-player` (Android): a load cancelled while `MediaPlayer` was still attaching its
  source leaked the handle, and an error reported right after "prepared" could resume the load twice.
- `kmptoolkit-audio-recorder`: cancelling `prepare` while its storage checks were pending left the
  recorder in `Preparing`, from which nothing — `prepare` included — was legal again. A `stop` or
  `cancel` whose caller was cancelled mid-way left the state `Recording` over a stopped engine; both
  now run to completion; the caller observes its cancellation afterwards.
- `kmptoolkit-scheduler` (Android): `schedule` threw when `AlarmManager` refused an alarm — Android 12+
  caps an app at 500 — despite promising never to throw for a platform refusal. It now returns
  `Failed(PlatformError)`.
- `kmptoolkit-notification`: a progress update whose title, body or buttons changed was coalesced
  like any other frame in the same bucket, leaving stale text on screen until the bar crossed into
  the next one. The bucket now holds back only frames that differ in nothing but the percentage; the
  rate limit (`minProgressInterval`) still applies to every determinate frame.
- `kmptoolkit-notification` (Android): below API 33 a post consulted the `PermissionHandler` for
  `POST_NOTIFICATIONS`, which does not exist there, so a handler answering "denied" silenced every
  notification on older devices. The check is skipped below 33.
- `kmptoolkit-location` (iOS): `openLocationSettings()` reached `UIApplication` on the calling thread;
  it now hops to the main thread, as the "any thread" contract promises.
- `kmptoolkit-location` (iOS): `observeLocation()` held its `CLLocationManager` delegate only weakly,
  so after a garbage collection updates could stop while the flow stayed open.
- `kmptoolkit-activity` (Android): a `withActivity` on another thread that found a finishing activity
  could clear an activity that resumed at the same moment.
- `kmptoolkit-scheduler` (Android): a handler provider throwing a checked exception crashed the process
  instead of dropping the alarm, as documented.
- Documentation: `kmptoolkit-activity` said an untracked activity resuming over a tracked one left the
  tracked activity reachable underneath. The tracked activity is paused while covered, so
  `withActivity` answers `null` until it resumes. `kmptoolkit-notification` said the iOS notifier
  overrides the three-argument `post`; it keeps the default.
- Documentation: `kmptoolkit-biometric` said `ComponentActivity` can host the prompt. It is
  `FragmentActivity`'s superclass — and a Compose activity's default base — so `authenticate` from it
  returns `NoPromptHost`. `kmptoolkit-audio-player` said the playback audio session keeps audio going
  at screen lock; that needs the `audio` background mode.

## [1.3.0] - 2026-09-13

### Added

- `kmptoolkit-haptics`: `HapticFeedback.isAvailable` answers whether the device can play haptics at
  all **without** playing anything — `perform` only reports `UNAVAILABLE` after it has already
  tried, which is too late for a decision such as "does this attention cue have any way to reach the
  user". Android reads `hasVibrator()`, iOS answers `true` (UIKit cannot tell), `noOpHapticFeedback()`
  answers `false`. The member has a default getter returning `true`, so the change is
  binary-compatible and an existing implementation keeps compiling — unless it already declares a
  property named `isAvailable`, which then needs `override`. A decorator should forward it. `RecordingHapticFeedback` gains a matching
  `isAvailable` property and a `(result, isAvailable)` constructor.
- `kmptoolkit-haptics` (Android): `HapticAttribution` and a `createHapticFeedback(context,
  attribution)` overload. `TOUCH` is what every instance did until now and remains the default;
  `NONE` plays the unattributed `vibrate(effect)`, which the user's touch-feedback switch does not
  silence — for a vibration that is not a reaction to a touch, and for an app adopting the module
  whose vibrations were unattributed before. The single-argument factory is unchanged. Purely
  additive.
- Documentation: `kmptoolkit-downloader` explains how an app that already stored downloads in the
  same layout under its own directory name keeps them — `DownloaderStorageConfig(baseDirectoryName =
  ...)` — and what happens to its users if it does not. Pinned by new Robolectric tests; no code
  change.

### Fixed

- `kmptoolkit-flashlight`: the promise that `Flashlight` is safe to call from any thread did not
  hold. The running blink job lived in a plain field, so two `start`s racing from different threads
  could each install a loop, leaving one blinking that no `stop` could reach — a torch that never
  goes dark. A new pattern's first flash could also be cut short by the previous loop's final "off",
  after either a replacing `start` or a `stop` just before it. Both platforms now share one blink loop
  that swaps the job atomically and makes every job wait for the one it replaced to finish; nothing
  in the public API changes. On iOS the torch is also looked up once per `start` instead of on every
  switch.
- `kmptoolkit-accelerometer` (iOS): two concurrent collections of one instance broke each other.
  `CMMotionManager` has a single update handler, so the second collection replaced the first one's,
  and whichever ended first called `stopAccelerometerUpdates` and silenced the other. An instance now
  runs one update stream that starts with the first collection, stops with the last, and delivers
  every sample to all of them — which is what Android already did.
- `kmptoolkit-accelerometer` (Android): a `samplingInterval` below 4 µs reached
  `SensorManager.registerListener` as `0`–`3`, which the platform reads as its `SENSOR_DELAY_*`
  constants — 3 µs meant `SENSOR_DELAY_NORMAL`, 200 ms — and one longer than `Int.MAX_VALUE` µs
  overflowed into a negative period. Short and non-positive intervals now request
  `SENSOR_DELAY_FASTEST`, and long ones are capped.
- Documentation: `kmptoolkit-accelerometer` and `kmptoolkit-proximity` said sensor callbacks arrive
  on the collecting thread's looper. With no `Handler` passed, `SensorManager` delivers them on the
  main looper. `kmptoolkit-proximity` also said an absent sensor's `observe()` never completes; the
  always-absent iOS implementation completes at once, which is now stated.

## [1.2.0] - 2026-09-13

### Added

- `kmptoolkit-language` and `kmptoolkit-language-compose` now also publish a **`jvm` (desktop)
  target**. `AppLanguage` is a type consumers put in the public API of their shared modules — a
  settings repository, a language picker, a screen's state — and a module compiled for desktop could
  not mention it at all while it resolved on only Android and iOS. Unlike the system-bars desktop
  target this is not a no-op: `applyLanguageGlobally` sets the JVM default locale for every category,
  `AppLanguage.System` restores the operating system's language, and `getSystemLanguageCode` reads it
  from the `user.*` system properties, which `Locale.setDefault` does not rewrite. `AppLocale`
  re-pins the default if something else moved it and keys the composition on the language code,
  since a desktop string resource is resolved only when its call composes. The desktop-target
  exception and its bar are restated in `docs/01-architecture.md` § "Desktop targets". Purely
  additive.

### Fixed

- `kmptoolkit-language-compose`: on Android, `AppLocale` provided `LocalContext` as the bare result of
  `createConfigurationContext`. On an activity that delegates to the underlying `ContextImpl`, so the
  context content saw was not the activity or a wrapper around it, and carried the device-default
  theme instead of the activity's: `LocalActivity` and every find-the-activity walk returned `null`
  under `AppLocale`, and an Android View hosted in Compose (a video player, a map) was inflated under
  the wrong theme. It is now the host context wrapped, with only its resources localized — the
  activity stays at the end of the chain and its theme stays in effect.
- Documentation: Android controllers must be created before the first activity resumes, and the
  docs never said so. The activity tracker learns which activity is current only from
  `onActivityResumed`, and Android offers no public way to ask for one that resumed before
  registration — so a controller created later, such as a lazy DI singleton first resolved by the
  theme during composition (which on Android runs after `onResume`), could not style the window on
  screen until the next resume. The contract is now stated on `createSystemBarsController`,
  `createScreenWakeLockController` and `createActivityAccess`, and in both getting-started guides;
  `ControllerCreationOrderTest` pins it, including the bounded recovery on the next resume.
- Documentation: the Android platform notes recommended the no-argument `enableEdgeToEdge()`, which
  installs a translucent navigation-bar scrim on API 26–28 and turns contrast enforcement back on for
  API 29+. Because this module deliberately never calls `enableEdgeToEdge`, following the docs left a
  faint band behind the navigation bar on three-button devices. The notes now give the two lines that
  avoid it.
- Documentation: the iOS platform notes now cover SwiftUI apps, whose window root is a hosting
  controller that never asks an embedded Compose view controller about the status bar. They show
  making the host the root from a `UIWindowSceneDelegate`, and warn off the app-delegate-owned window,
  which leaves the UIScene lifecycle and builds the UI on background launches. The note on activity
  recreation, which claimed a replay to an activity resumed before the controller existed, now agrees
  with the creation-order contract, as does the matching KDoc in `kmptoolkit-activity`.
- KDoc: `applyLanguageGlobally` said `AppLanguageHolder` applies only on a `setLanguage` that changes
  the language; it applies on every call. `StatusBarLuminanceProbe` pointed screens at
  `setStatusBarStyle` / `setNavigationBarStyle`, which do not exist in this API.

## [1.1.0] - 2026-09-12

### Added

- `kmptoolkit-systembars`: `IosSystemBarsController.prefersHomeIndicatorAutoHidden`, to be returned
  from your host's override of the same name. iOS has no navigation bar, so
  `SystemBarsVisibility.isNavigationBarVisible` was inert there; it now drives the home indicator,
  which is the nearest thing a cross-platform "hide the bottom bar" claim can mean on that platform —
  `SystemBarsVisibility.Immersive` hides both bars on Android and the status bar plus the home
  indicator on iOS. The controller invalidates it alongside the status bar on every configuration
  change. Added as a **default interface member**, so no existing implementation of
  `IosSystemBarsController` needs to change. Purely additive.
- New `kmptoolkit-activity` module: `ActivityAccess`, `ActivitySubscription` and
  `createActivityAccess(application, isTracked)` — scoped access to the resumed Android activity,
  with no getter to leak through and a weak reference cleared by the framework's own lifecycle
  callbacks. `kmptoolkit-systembars` and `kmptoolkit-permission` each carried a private copy of this
  code; both now depend on the one artifact, which changes neither module's public API.

  It is the suite's first **Android-only** artifact. Not because iOS support is unfinished, but
  because UIKit has no counterpart to an `Activity` — an iOS `actual` here could only be an
  interface that compiles and does nothing. Depend on it from `androidMain`. The bar a second
  Android-only module would have to clear is in `docs/01-architecture.md` § "One module is
  Android-only".
- `kmptoolkit-systembars`: `createSystemBarsController(activityAccess, initialConfig)` and
  `createScreenWakeLockController(activityAccess)`, so a consumer can say *which* activities the
  controller is allowed to act on. The `Context` overloads track every activity in the process,
  which is right when the bars belong to whichever window the user is looking at — and wrong as soon
  as the process hosts a window the app does not own the appearance of. An in-process picker or
  sign-in activity would otherwise be handed the configuration the app last set, including a
  fullscreen one a screen underneath had claimed, and a keep-screen-awake flag would follow the user
  into it. `createActivityAccess(application) { it is MainActivity }` fixes both. Purely additive;
  the `Context` overloads are unchanged and still track everything.
- `kmptoolkit-language`: `AppLanguage(code)` and `isRightToLeft(code)`, deriving reading direction
  from the writing system instead of making every consumer state it. Which languages an app offers
  is a product decision this module stays out of; which direction Arabic reads in is not, and
  `isLtr = true` typed next to `"fa"` lays Persian out left-to-right with nothing failing. An
  explicit script subtag outranks the language (`az-Arab` is right-to-left, `az` is not), and an
  unrecognised tag is reported left-to-right — the safe direction to be wrong in. The two-argument
  constructor still works and still wins. Purely additive.
- `kmptoolkit-systembars`: `createHeadlessSystemBarsController()`, a controller with the full layer
  model and no window behind it, in the **main** artifact rather than the testing one. `@Preview`
  functions compile into production source, so a screen that resolves a controller — or uses
  `SystemBarsEffect` — cannot reach `RecordingSystemBarsController` from a `testImplementation`
  artifact, and every consumer with previews was left hand-rolling the same empty
  `SystemBarsController`. It is headless rather than inert: overrides stack and release exactly as
  on a device, so a preview reading `config` back sees a real answer. It is also what the `jvm`
  target's `createSystemBarsController()` returns. Purely additive.
- `kmptoolkit-systembars-testing` now also publishes a **`jvm` target**, matching
  `kmptoolkit-systembars`. The fixtures are pure Kotlin with no platform code; without this, the
  shared phone-and-desktop UI tree the desktop exception exists for could not resolve the double
  from `commonTest`. Purely additive.
- `kmptoolkit-systembars-testing`: `RecordingSystemBarsController`, a `SystemBarsController` double
  that layers overrides exactly as the real controller does and records every configuration that
  would have reached a window. `activeOverrideCount` exists so a teardown test can assert a screen
  left no layer behind. Not thread-safe, deliberately — see
  `docs/kmptoolkit-systembars/06-testing.md`.
- `kmptoolkit-systembars` now also publishes a **`jvm` (desktop) target** — the only module in the
  suite that does (at the time of 1.1.0). The module's premise is that a screen states what it wants from the bars without
  knowing where it runs, so a Compose Multiplatform app sharing one UI tree between phone and
  desktop could not compile that tree at all while the types resolved on only two of its three
  targets. Desktop has no system bars, so every platform call in `jvmMain` is a no-op
  (`createSystemBarsController()` and `createScreenWakeLockController()` are the JVM factories);
  the layer stack — per-axis ownership, restore-by-removal, no lost update under concurrency — is
  `commonMain` and behaves identically, so `config` always holds what the shared tree asked for.
  Purely additive: no existing target, artifact or symbol changes. See
  `docs/01-architecture.md` § "One module publishes a desktop target".

- `kmptoolkit-systembars`: `ScreenWakeLockController`, a keep-screen-awake primitive
  (`Window.FLAG_KEEP_SCREEN_ON` / `UIApplication.idleTimerDisabled`) unrelated to the bars, created
  with `createScreenWakeLockController(context)` (Android) / `createScreenWakeLockController()`
  (iOS). Purely additive — `SystemBarsController` and every other existing symbol is unchanged.
- `kmptoolkit-systembars-testing`: new module holding `RecordingScreenWakeLockController`, a
  `ScreenWakeLockController` double for `testImplementation`.
- `kmptoolkit-systembars`: `AutoSystemBarsIconStyle`, an opt-in composable that samples the pixels
  drawn under both bars and derives a contrasting icon style for each, and
  `StatusBarLuminanceProbe` / `createStatusBarLuminanceProbe()` for triggering an on-demand
  re-sample. Ported from Tahfeez's `AutoSystemBarsIconStyle`, adapted to publish its derived style
  as one `SystemBarsOverride` this composable pushes and updates in place (this module's existing
  layered-override model) rather than writing a flat controller's icon-style setters directly, so a
  screen's own `SystemBarsEffect` still wins any axis it explicitly claims. Requires a new
  `androidx.lifecycle:lifecycle-runtime-compose` dependency in `commonMain`, needed to pause
  sampling while the host is backgrounded. Purely additive — every existing symbol is unchanged.
- New `kmptoolkit-language` module: `AppLanguageHolder`, `AppLanguage` (a BCP-47 code and a reading
  direction — no fixed language list, no display names), `AppLanguageCatalog` /
  `createAppLanguageCatalog`, `applyLanguageGlobally()` / `getSystemLanguageCode()`, and Android's
  `localizedContext()` and `LocalizedApplicationResources`. Ported from Tahfeez's `core/language`,
  generalized to carry no fixed language list or user-facing text and to depend on no storage or DI
  framework of its own.

  `AppLanguageCatalog` is the module's answer to the questions that need the *set* of supported
  languages to answer, without the library knowing how many an app has: which language to serve a
  device whose own language you do not offer (whole tag first, then primary subtag, so `pt-BR` finds
  your `pt`), what string to persist for a selection, and what a previously persisted string means
  today. You build one from your own list; display names and flags stay with you. `systemId` — the
  persisted identity of "follow the device" — is a defaulted parameter rather than a constant, so an
  app with existing values on disk can keep them.

  `LocalizedApplicationResources` (Android) is the piece most easily missed: Android rebuilds the
  process-global default locale from the *Application's* resources on every configuration delivery,
  so without it the app silently reverts to the device language on any change that does not recreate
  the activity — a 180° rotation, a window resize inside the same size bucket, an external display.
  Install it by overriding `Application.getResources()`; see
  `docs/kmptoolkit-language/05-platform-notes.md`.

  `AppLanguageHolder.setLanguage` applies the platform locale on **every** call, including one
  passing the language already in effect. The platform default is shared state the OS itself
  rewrites, so re-asserting it is the point; `languageFlow` and `onLanguageChanged` remain
  change-only.
- New `kmptoolkit-language-compose` module: `AppLocale` and `Modifier.mirrorOnRtl()` /
  `mirrorOnLtr()`. Split from `kmptoolkit-language` so the base module stays plain Kotlin.

  `AppLocale(language, resolvedLanguage, content)` takes the selection *and* the resolved
  language: the first is what the platform locale is pinned to — passing `AppLanguage.System` pins
  the device's language rather than whatever it is set to today — and only `isLtr` is read from the
  second. `resolvedLanguage` has no default on purpose: defaulting it to `language` would let
  `AppLocale(selected) { … }` compile and then read `AppLanguage.System.isLtr`, which is a
  placeholder, laying an Arabic device on "follow system" out left-to-right with nothing to show for
  it. Its platform halves differ, deliberately: Android re-pins the process default synchronously
  before `content` composes and provides a localized `LocalConfiguration`/`LocalContext`, so a
  language change keeps the subtree's remembered state; iOS keys the composition on the language
  code, which is the only mechanism available there and does not. See
  `docs/kmptoolkit-language-compose/05-platform-notes.md`.
- `kmptoolkit-permission`: `SpecialPermission` and `SpecialPermissionHandler`, for Android's
  "special access" grants that have no in-app request dialog — `EXACT_ALARM`, `OVERLAY`,
  `WRITE_SETTINGS`, `ALL_FILES_ACCESS`, `USAGE_STATS_ACCESS`, `IGNORE_BATTERY_OPTIMIZATIONS`,
  `NOTIFICATION_LISTENER_ACCESS`, `DO_NOT_DISTURB_ACCESS`. Created with
  `createSpecialPermissionHandler(context, logger)` (Android) / `createSpecialPermissionHandler()`
  (iOS); every entry is always granted, with nothing to open, on iOS. Ported from Tahfeez's
  `core/permission`, adapted to this module's factory-function convention (no Koin). Purely
  additive — `PermissionHandler` and every other existing symbol is unchanged.
- `kmptoolkit-permission-testing`: `RecordingSpecialPermissionHandler`, a `SpecialPermissionHandler`
  double for `testImplementation`.
- `kmptoolkit-location`: `LocationServicePrompt` and `LocationProvider.promptToEnableService()` (a
  **default interface method**, so no existing `LocationProvider` implementation — including a
  consumer's own — needs to change). Both factory-built providers only ever report `ALREADY_ON` /
  `UNSUPPORTED`: an in-place resolution dialog needs Google Play Services on Android, which this
  module deliberately does not depend on, and iOS exposes no equivalent API at all — see
  `docs/kmptoolkit-location/05-platform-notes.md`. Purely additive.

- `kmptoolkit-uploader`: `UploadTransport`, a ready-made executor for `AttemptResult.Detached`
  covering the common case — a plain multipart HTTP upload that must keep going after the process
  dies. `createWorkManagerUploadTransport` (Android) turns `execute()` into one `WorkManager` job
  per item (unique-keyed, so a re-hand joins rather than duplicates), streams the multipart body
  from disk without buffering it, and reports the outcome to whichever `UploaderEngine` is
  registered through the existing `UploaderEngineRegistry`. `UploadRequest`/`UploadField` are
  encoded into WorkManager's own primitive `Data` by hand — no new serialization dependency.
  `classify: (UploadResult) -> SettleResult` (default: `defaultUploadClassification`) lets you map
  HTTP outcomes onto the queue's vocabulary yourself. No iOS transport yet — a background
  `NSURLSession` needs your app's own `AppDelegate` to forward
  `application(_:handleEventsForBackgroundURLSession:completionHandler:)`, the same OS-mandated
  cooperation the existing iOS wake scheduler already requires for `BGTaskScheduler`; see
  `docs/kmptoolkit-uploader/08-upload-transport.md`. Purely additive — every existing symbol,
  including `AttemptResult.Detached` itself, is unchanged.

### Changed

- `kmptoolkit-systembars`: `DialogWindowSystemBarsEffect` now collects the controller's configuration
  lifecycle-aware (`collectAsStateWithLifecycle`) instead of unconditionally, matching
  `AutoSystemBarsIconStyle` — a backgrounded dialog window is neither read from nor written to, and
  the configuration is re-read on the way back to `STARTED`. No API change.

### Fixed

- `kmptoolkit-systembars`: a released `SystemBarsOverrideHandle` could release or overwrite a layer
  belonging to a *later* override. Override ids were derived from the layers currently on the stack,
  so an empty stack restarted the sequence and a dead handle came back to life aliasing whatever was
  pushed next. Reaching it needed the stack to drain in between — one screen leaving, another
  arriving, and the first then releasing or updating its handle a second time — at which point the
  arriving screen's bars were silently cleared or rewritten. Ids are now part of the same atomic
  state as the stack itself and are never reused, including across `SystemBarsController.release()`.
  `RecordingSystemBarsController` was already correct here and now has the matching parity cases.
- `kmptoolkit-location`: the iOS `LocationProvider` now creates and starts every `CLLocationManager`
  on the main queue. Previously a caller reaching `getCurrentLocation()` / `observeLocation()` from
  `Dispatchers.Default` (a Kotlin/Native worker thread, which has no run loop) could see the manager
  created there too — CoreLocation delivers delegate callbacks on the run loop of the thread that
  created the manager, so on such a thread neither a fix nor a failure would ever arrive, and the
  call would suspend forever rather than time out or fail.

## [1.0.2] - 2026-09-04

No public API change. Re-release of `1.0.1`, whose Maven Central deployment never completed
because the CI signing step failed on a misconfigured repository secret (see `RELEASING.md`
§ Troubleshooting). Every `kmptoolkit-*` artifact and the BOM are published at this version.

## [1.0.1] - 2026-08-29

### Removed

- **Breaking:** `kmptoolkit-coroutines` and `kmptoolkit-coroutines-testing` are no longer part of
  the suite. `AppDispatchers` was a three-field dispatcher-seam interface whose only internal
  consumer, `kmptoolkit-session`, used exactly one of those fields — and `kotlinx-coroutines-test`'s
  own `TestDispatcher` already covers what `TestAppDispatchers` existed to provide, with no custom
  type needed.
- **Breaking:** `kmptoolkit-session` and `kmptoolkit-session-testing` are no longer part of the
  suite. `SessionManager`, `SessionCleaner`, `SessionRevoker`, and the rest of the module's public
  API are gone, along with the `RecordingSessionCleaner`/`RecordingSessionRevoker` test doubles;
  no other module in the suite depended on either artifact.
- **Breaking:** `kmptoolkit-settings` is no longer part of the suite. `AppSettings`, `FontScale`,
  `ThemeMode`, `LanguageTag`, `LanguageApplier`, and the rest of the module's public API are gone.
  It was the one module that prescribed *what settings an app should have* instead of exposing a
  platform capability, and it had no dependents inside the suite.
- **Breaking:** `kmptoolkit-platform` and `kmptoolkit-platform-testing` are no longer part of the
  suite: `ConnectivityObserver`, `DeviceInfo`, `FilePicker`, `ScreenWakeLock`, `CrashLogStore`,
  `UrlOpener`, `ReducedMotionProbe`, and the public `ActivityAccess`/`ActivitySubscription`/
  `createActivityTracker` API are all gone, along with every fake in `kmptoolkit-platform-testing`.
  Nothing in the suite used the capabilities beyond `ActivityAccess`; that one is now a private
  implementation detail duplicated inside each of its three consumers instead — see the `Changed`
  entry below.

### Changed

- **Breaking:** `kmptoolkit-outbox`, `kmptoolkit-outbox-testing`, and `kmptoolkit-outbox-sqldelight`
  are renamed to `kmptoolkit-uploader`, `kmptoolkit-uploader-testing`, and
  `kmptoolkit-uploader-sqldelight`. The package moves from
  `io.github.jamal_wia.kmptoolkit.outbox` to `io.github.jamal_wia.kmptoolkit.uploader`, and every
  public type is renamed to match — `Outbox` to `Uploader`, `OutboxItem` to `UploaderItem`,
  `OutboxEngine` to `UploaderEngine`, `OutboxConfig` to `UploaderConfig`, `OutboxStore` to
  `UploaderStore`, `OutboxHandler` to `UploaderHandler`, `OutboxClock` to `UploaderClock`,
  `OutboxEngineRegistry` to `UploaderEngineRegistry`, `FakeOutbox` to `FakeUploader`,
  `InMemoryOutboxStore` to `InMemoryUploaderStore`, `OutboxStoreContract` to
  `UploaderStoreContract`, `SqlDelightOutboxStore` to `SqlDelightUploaderStore`, and the rest of
  each module's API accordingly. `kmptoolkit-outbox-sqldelight`'s table and index names change from
  `kmptoolkit_outbox_item*` to `kmptoolkit_uploader_item*` — an existing on-disk database's queue
  table is not carried forward automatically; a consumer with data already committed under the old
  name is responsible for migrating it. There is no compatibility alias for the old coordinates,
  package, or type names.
- **Breaking:** `createBiometricGate` and `createPermissionHandler` (Android) no longer take an
  `activityAccess: ActivityAccess` parameter, and `createSystemBarsController` (Android) takes a
  `context: Context` in its place. This follows from removing `kmptoolkit-platform`, above:
  `ActivityAccess` could no longer be a type the three modules share, so each now tracks the
  currently resumed activity with its own private, weakly-held tracker instead of the caller
  building one with `createActivityTracker(application)` and passing it to all three. A consumer
  using all three modules now gets three `Application.ActivityLifecycleCallbacks` registrations
  instead of one, which is harmless but was worth naming.
- Every module now publishes exactly two Apple targets, `iosArm64` and `iosSimulatorArm64`. The
  legacy Intel-simulator target `iosX64` is no longer declared anywhere: it is superseded by
  `iosSimulatorArm64` on Apple-silicon Macs, Compose Multiplatform 1.11+ publishes no artifact for
  it, and dropping it cuts roughly a fifth off the suite's published-file count — which matters
  against Maven Central's per-namespace monthly limits (see `RELEASING.md`). No public declaration
  changed: the `.klib.api` diffs are confined to their `Targets:` header line. Consumers building
  for the Intel iOS simulator cannot use this suite.

## [1.0.0] - 2026-08-23

### Added

- `kmptoolkit-coroutines` — `AppDispatchers` dispatcher seam and its `DefaultAppDispatchers`
  production implementation.
- `kmptoolkit-coroutines-testing` — `TestAppDispatchers` double, published separately so
  `kotlinx-coroutines-test` stays off consumers' runtime classpath.
- `kmptoolkit-logging` — `Logger` / `LogLevel` / `LogSink` / `LoggerFactory`. No global logger
  state and no third-party logging dependency; bridge to Kermit, Timber or a crash reporter by
  writing a `LogSink`.
- `kmptoolkit-haptics` and `kmptoolkit-haptics-testing` — `HapticFeedback` reporting a typed
  `HapticResult` rather than throwing or failing silently. Vibrations are attributed as
  `USAGE_TOUCH`, so the user's system haptics settings actually govern them.
- `kmptoolkit-flashlight` and `kmptoolkit-flashlight-testing` — a `Flashlight` interface that
  blinks the camera torch in one of two `FlashPattern` rhythms, built as a deliberate mirror of
  `kmptoolkit-haptics`: same best-effort contract, same shipped test fake. Needs no permission on
  either platform — `CameraManager.setTorchMode` on Android requires none at all, and iOS only
  gates a capture session behind camera permission, which this module never opens — and every call
  degrades to a silent no-op on hardware with no flash unit rather than throwing.
- `kmptoolkit-audio-player` and `kmptoolkit-audio-player-testing` — `AudioPlayer` over a pluggable
  `PlaybackEngine` SPI, so the state machine lives in common code and is testable without a device.
  `MediaPlayer` and `AVPlayer` engines ship with it.
- `kmptoolkit-audio-recorder` and `kmptoolkit-audio-recorder-testing` — `AudioRecorder` with an
  8×6 transition table where every illegal call is inert and typed rather than thrown. Operations
  that can touch the filesystem suspend; operations that only move recorder state do not.
- `kmptoolkit-scheduler` and `kmptoolkit-scheduler-testing` — exact-time one-shot local alarms.
  A missing `SCHEDULE_EXACT_ALARM` downgrades to an inexact alarm and says so through
  `AlarmScheduleResult.Inexact` instead of failing or downgrading silently.
- `kmptoolkit-storage` and `kmptoolkit-storage-testing` — plain and encrypted key-value storage
  plus `DeviceIdProvider`. Encryption uses AndroidKeyStore and `Cipher` directly rather than Tink,
  which keeps roughly a megabyte out of every consumer. The iOS Keychain queries are built with
  `CFDictionaryCreateMutable`, not a bridged Kotlin `Map`, which iOS 26 rejects with `errSecParam`.
- `kmptoolkit-platform` and `kmptoolkit-platform-testing` — connectivity, device info, reduced
  motion, URL opener, file picker, screen wake lock, and a crash log store. Connectivity reports a
  tri-state so a missing `ACCESS_NETWORK_STATE` is never mistaken for being offline.
- `kmptoolkit-logging-overlay` — an on-screen log overlay wired through `kmptoolkit-logging`'s
  `LogSink`. Debug builds only: bounded buffer, no PII filtering, gating is the consumer's job.
- `kmptoolkit-permission` and `kmptoolkit-permission-testing` — a headless rationale → request →
  settings flow. The catalog is a closed enum of the three permissions whose mapping is exercised
  on both platforms; location and photo library are excluded because iOS models them in ways the
  status type cannot honestly express.
- `kmptoolkit-biometric` and `kmptoolkit-biometric-testing` — a biometric gate returning typed
  outcomes that distinguish no-hardware, not-enrolled, transient lockout and permanent lockout.
  Prompt copy has no defaults, so the library's words cannot ship by accident.
- `kmptoolkit-settings` — font scale, theme mode and app language over `kmptoolkit-storage`,
  exposed as `StateFlow`s. The font scale is a validated multiplier rather than a fixed set of
  named steps and the language is a canonicalised BCP 47 `LanguageTag` rather than an enum, so
  neither the donor app's typography scale nor its language list ships to anyone. A failed write
  leaves the flow untouched and returns a typed error instead of showing a choice that reverts at
  the next launch, and everything that could not be read is reported in `SettingsLoad.problems`.
  `LanguageApplier` applies the language through the framework `LocaleManager` on Android 13+, the
  process locale defaults below it, and `AppleLanguages` on iOS — without an `androidx.appcompat`
  dependency.
- `kmptoolkit-systembars` — Compose system-bar control built as a base configuration plus a stack
  of per-axis override layers, so leaving a screen removes exactly that screen's contribution
  instead of restoring a snapshot that may since have gone stale.
- `kmptoolkit-notification` and `kmptoolkit-notification-testing` — local notifications. A
  `NotificationChannelSpec` keeps Android's concept and documents per field what iOS actually does
  with it, rather than pretending a `UNNotificationCategory` is a channel: a category declares
  action buttons and has no name, sound, importance, or mute switch. Posting returns the first
  reason a user would not have seen the notification.
- `kmptoolkit-session` and `kmptoolkit-session-testing` — session state plus a `SessionCleaner`
  fan-out that runs every cleaner even when others fail, reports failures instead of swallowing
  them, and ends the session regardless. A failing `SessionRevoker` never blocks local teardown,
  so signing out works offline.
- `kmptoolkit-bom` — pins every artifact to one version. Its constraint list is derived from the
  projects that exist rather than maintained by hand.
- `kmptoolkit-outbox` and `kmptoolkit-outbox-testing` — a transactional outbox: a durable effect
  queue with per-handler retry policies, strict FIFO ordering channels, constraint gating, and
  detached delivery under a self-expiring lease. **Storage is an SPI, not a dependency** — the
  module ships no database at all, which is the one thing that made the donor's otherwise
  well-tested engine unreusable. `kmptoolkit-outbox-testing` ships a complete `InMemoryOutboxStore`
  and `OutboxStoreContract`, a runnable check of every invariant a store must hold, so a custom
  store can prove itself rather than be reviewed.
- `kmptoolkit-outbox-sqldelight` — the reference implementation of the outbox storage SPI, over
  SQLite. Ordering uses an `AUTOINCREMENT` sequence rather than a timestamp, so two enqueues in the
  same millisecond keep their order and a rowid freed by a delivered item is never reused beneath a
  waiting one. It passes all 30 checks of `OutboxStoreContract` unmodified on both platforms.
- `kmptoolkit-accelerometer` and `kmptoolkit-accelerometer-testing` — raw accelerometer readings
  as a cold `Flow<AccelerometerSample>`, registering the platform sensor on collection and
  releasing it on cancellation rather than on an explicit `close()`. Both platform factories take
  a `samplingInterval: Duration` (200 ms default on each) instead of a hardcoded rate, and iOS
  scales Core Motion's readings from g to m/s² so both platforms report the same unit.
  `kmptoolkit-accelerometer-testing` ships `ScriptedAccelerometer`, which replays a canned sample
  list per collector and counts registrations so a test can prove a collector was actually
  released.
- `kmptoolkit-location` and `kmptoolkit-location-testing` — platform-agnostic access to the
  device's geographic position: a one-shot suspend fun for a single fix, a `Flow` for continuous
  updates, and a suspend check for the device-wide location service toggle, independent of the
  app's permission. Raw coordinates only — no caching, no permission UI. The Android side is plain
  `android.location.LocationManager` rather than Play Services' `FusedLocationProviderClient`, the
  same reasoning that keeps `kmptoolkit-storage` off Tink: no other module here depends on Play
  Services, and the fix-quality gain was not worth becoming the first one that does. Both
  platforms cap a single-fix request with a timeout, so a device with no signal cannot suspend
  `getCurrentLocation` forever.
- `kmptoolkit-proximity` and `kmptoolkit-proximity-testing` — a proximity sensor seam:
  `ProximitySensor` reports a cold, event-driven `Flow<Boolean>`, and `ProximityRule.isNear` folds
  a raw distance into it by comparing against the smaller of a five-centimetre threshold and the
  sensor's own maximum range, since most units are binary and answer only `0` or their own
  maximum. iOS has no proximity API to build on at all — Core Motion exposes none, and
  `UIDevice`'s own monitoring is iPhone-only and tied to blanking the screen — so there
  `isAvailable` is permanently `false` rather than a gap this module could close later.
- `kmptoolkit-downloader` and `kmptoolkit-downloader-testing` — a resumable background-download
  engine for the assets an app can't ship inside its binary. **The platform transfer itself is an
  SPI, not a dependency** — the module ships no HTTP client, only storage (Android and iOS) and the
  retry/commit state machine around it. Nothing about an in-flight download is persisted except a
  stall counter: "is a transfer running" is answered by the transfer SPI, "is it done" by the file
  on disk, so a process crash needs no recovery pass — the next `ensureAvailable` call re-derives
  everything from those two questions and resumes from whatever temp file survived. A resource is
  also verified, not merely present, before it counts as committed: a `ZipArchive` unit proves
  itself by an extraction marker, and a `SqliteDatabase` unit can carry its own expected row count
  for the engine to check the file against. `kmptoolkit-downloader-testing` ships `FakeDownloader`
  and `FakeDownloaderStorage`.
- Repository infrastructure: composite `build-logic` with `kmptoolkit.library` /
  `kmptoolkit.compose` / `kmptoolkit.publish` / `kmptoolkit.androidtest` convention plugins,
  version catalog, Maven Central publishing via the vanniktech plugin, `explicitApi()` +
  ABI validation, CI publish workflow.
