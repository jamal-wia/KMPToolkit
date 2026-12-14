# kmptoolkit-audio-recorder — Platform notes

What the consuming app declares, what each platform really does, and what was never observed. Setup snippets are in
[getting started](02-getting-started.md#2-set-up-your-app-per-platform).

## Permissions and manifest entries — your responsibility

The module declares none and requests none (desktop macOS excepted: `prepare()` asks while the permission is
undecided).

| Platform | What | For |
|---|---|---|
| Android | `RECORD_AUDIO` (runtime) | every recording, device audio included |
| Android | `MODIFY_AUDIO_SETTINGS` | communication mode and the Bluetooth headset microphone have no effect without it |
| Android | foreground service of type `microphone` / `mediaProjection` | background recording / device audio |
| iOS | `NSMicrophoneUsageDescription` | the microphone; without it the app is terminated |
| iOS | `UIBackgroundModes` `audio` | recording in the background or with the screen locked |
| iOS | App Group on app and extension | broadcast audio |
| macOS JVM | `NSMicrophoneUsageDescription`, `NSAudioCaptureUsageDescription`, hardened runtime `audio-input` entitlement | microphone, device audio |
| Windows JVM | the desktop-apps microphone privacy switch | the microphone |

## Formats

| | Android (min API 24) | iOS | Desktop JDK 21 | macOS / Windows JDK 22+ | Linux |
|---|---|---|---|---|---|
| Live stream, WAV, FLAC | yes | yes | yes | yes | yes |
| AAC (`.m4a`) | yes | yes, up to 2 channels | no | yes, up to 2 channels | no |
| Opus (`.ogg`) | API 29+ | no | no | no | no |

M4A is written by the platform muxer to its path and is not readable if the process dies. WAV, FLAC and Opus files are
written as the audio arrives.

## Android

- Capture is `AudioRecord`; float is tried first, then 32-bit, 24-bit and 16-bit as the version allows. The rate is the
  requested one; with `AllowLibraryResampler`, 48 or 44.1 kHz is opened when it is refused and converted.
  `ActualFormat.deviceSampleRate` is always `null`.
- Processing is off by default: the source is `UNPROCESSED` where supported, otherwise `VOICE_RECOGNITION`. Noise
  suppression or echo cancellation use `VOICE_COMMUNICATION`. A feature the device lacks is `HARDWARE_ABSENT`; voice
  isolation is `PLATFORM_CANNOT`. `OpusApplication` is ignored.
- Input selection includes Bluetooth; `preferHighQuality` has no effect. A Bluetooth headset whose input is not listed
  when recording opens is not pinned, so its removal is not reported as a lost device.
- **Communication device:** when the last holder releases, the library clears its own communication-device request and
  restores the mode. It does not re-request an earlier device: **a choice your app made before recording is withdrawn**,
  also if another party changed the device meanwhile. Set it again afterwards if you need it.
- Device audio: API 29+, a `MediaProjection` per session. Only `MEDIA`, `GAME` and `UNKNOWN` usages can be captured;
  apps that opt out are silent; voice calls are never captured. The common `DeviceAudioScope` sources are refused.
- Silencing is detected from API 29; on 24 to 28 a silenced recording is simply silent. A start refused by the system
  is `StartRefused(UNKNOWN)`, never `BACKGROUND_RESTRICTED`; a silenced start shows as `InputSilenced`. Below API 29 a
  microphone that does not record after start is `MicrophoneBusy(null)`.
- Platform overruns are not detected.
- Monitoring takes mono or stereo. No foreground service or wake lock is created.

## iOS

- Capture runs on an `AVAudioEngine` shared with the suite's players, and one coordinator owns the `AVAudioSession`
  (`managesAudioSession = false` leaves it to you). Mode is `measurement` without processing, `voiceChat` with it.
- Echo cancellation and noise suppression come only together, gain control only with both; anything else is
  `COMBINATION_NOT_OFFERED`. Voice isolation cannot be switched on by an app: the user does it in the system picker
  (`showSystemMicrophoneModePicker`), and `AppliedProcessing.systemMicrophoneMode` reads it back.
- Bluetooth: `BluetoothHeadset` enables the hands-free profile (full-band recording where iOS 26 and the headset support
  it and `preferHighQuality`); `BuiltInWithBluetoothOutput` keeps A2DP output with the built-in microphone.
- Device audio: only `DeviceAudioScope.ThisApp` (what the suite itself plays: live player, monitor, file and video
  players; not streamed HLS items, and clocks are not aligned) and a broadcast extension. No app can capture other apps
  otherwise. A broadcast needs no permission of your app; the user starts it.
- Silencing is not reported (`silenceReporting` is `PLATFORM_CANNOT`); interruptions are.
- Files are created with the `CompleteUnlessOpen` protection class, so they can be written while the device is locked.
- Extension-written WAV or FLAC (`BroadcastOutputs`) is not available yet, and there is no Opus.
- A tap or connection with a format the system rejects raises an Objective-C exception Kotlin cannot catch.

## Desktop (JVM)

Capture goes through Java Sound (`javax.sound.sampled`), part of JDK 21, on macOS, Windows and Linux.
Linux has no native host yet: it records through Java Sound on every runtime.
On macOS and Windows with JDK 22+, `DesktopAudioBackend.Auto` and `Native` use CoreAudio or WASAPI instead (see
"macOS native" and "Windows native" below; a run on JDK 22+ needs `--enable-native-access=ALL-UNNAMED` to stay free of
warnings). Elsewhere `Auto` and `JavaSound`
behave the same and `Native` answers everything as unsupported (`UNSUPPORTED_RUNTIME`). The two lists below describe
Java Sound.

What works: the live stream, levels, custom processors, pause and resume, the device list, the choice of the system
default or a named device (`InputSelection.Device`), monitoring with `requireHeadphones = false` (no desktop host, native or not,
tells whether the output is a headphone).

What does not:

- AAC files: `UnsupportedCodec`. WAV and FLAC files are written. Opus is not offered on desktop.
- Noise suppression, echo cancellation, gain control and voice isolation: `UnsupportedProcessing`. What the operating
  system itself does to the signal is not visible to Java, so the read-back says `Applied.Unknown`.
- Device audio: `UnsupportedSource`.
- A choice of input by kind (built-in, wired, Bluetooth): `InputUnavailable`. Java Sound tells no device kinds, and
  monitoring that requires headphones is refused for the same reason.
- A channel count the device does not take, or a sample rate it does not take under `RateConversion.PlatformOnly`:
  `UnsupportedFormat`. With `AllowLibraryResampler` the recorder opens 48 or 44.1 kHz and converts.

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

- **The microphone is captured at its own sample rate** (usually 48 kHz). A request for another rate is
  `UnsupportedFormat`, unless it asks for voice processing, which converts.
- Noise suppression and echo cancellation come only together, and gain control only with both: a request for one of the
  three alone, or for gain control with just one of the others, is `UnsupportedProcessing`. Voice isolation is
  unsupported.
- Echo cancellation removes only what the voice unit plays itself. While a voice recording runs, the first
  voice-communication playback of the process on the default output goes through it; other playbacks, and one on a named
  device that is not the default output, are not cancelled. Switching the playback over leaves a short gap in it.
- Other applications are turned down as little as the system allows while the voice unit runs.
- Device audio of `ThisApp` or of a `Process` needs that process to be playing when the recording is prepared; macOS
  knows no audio object for a silent one, and the source is `InputUnavailable`.
- A choice of input by kind works. Device audio needs macOS 14.2 and delivers the system's stereo float format, so ask for two
  channels: a mono request is refused.
- One process is captured without its children only: `DeviceAudioScope.Process` needs `includeChildren = false`, the
  default `true` is `UnsupportedSource`. Windows is the other way round, so portable code chooses by the answer of
  `AudioInputs.support`. What the whole-system scope contains differs too: see each platform's notes.
- The system scope leaves this app's own sound out.
- AAC is written by the system encoder at its standard rates, one or two channels.
- A denied audio-capture permission is expected to yield silence, not an error.
- The permission is reported, and `prepare()` asks for it while it is undecided.

### Windows native (JDK 22+)

- **The microphone is captured at the device's mix rate** (usually 48 kHz). A request for another rate is
  `UnsupportedFormat`.
- A recording on the default device follows it to another one, keeping the rate and channels it started with.
- A processed (voice) capture holds the microphone only while it records, and its audio carries no capture time.
- Noise suppression, echo cancellation and gain control come from the Voice Capture DSP, which gives mono at 8000,
  11025, 16000 or 22050 Hz only; a processed request at another rate or in stereo is `UnsupportedFormat`. Voice
  isolation is unsupported.
- A choice of input by kind works. Device audio delivers the mix rate of the output device; one process needs build
  20348 and is captured with its children only (`includeChildren = false` is unsupported). The system scope includes
  this app's own sound.
- AAC is written by Media Foundation at 44.1 or 48 kHz, one or two channels.
- The permission is read from the privacy switches; Windows shows no prompt.

On one Windows PC (build 26300, over SSH, no microphone and only a virtual output), device listing, the permission read,
silent playback, loopback and process loopback, the settings of the Voice Capture DSP and AAC writing were run for real.

None of the desktop behaviour has been observed on a real microphone: the tests drive fakes. On one Mac, device listing,
the permission read, silent playback and AAC writing were run for real.

## When the system ends a recording

See [the guide](03-guide.md#when-the-system-ends-a-recording). Android: silencing ends a recording after the input has
stayed silenced for 400 ms. iOS: an app suspended while recording is told on return, so stop on backgrounding if you
have no background mode. Desktop: a stream of exact zeros is only reported (`InputSilenced`), it never ends a recording.

## Verified on a device

Nothing below has been observed on a device or a real microphone; the tests drive fakes.

| Area | Status |
|---|---|
| Android capture, effects, codecs, muxer, routing, Bluetooth, projection, monitoring, live playback | not observed |
| iOS capture, converter, voice processing, routes, monitoring, app-audio tap, broadcast across processes, locked-device writing | not observed |
| macOS microphone, voice processing, process tap | not observed (device listing, permission read, silent playback and AAC writing ran on one Mac) |
| Windows microphone and capture DSP | not observed (device listing, permission read, silent playback, loopback, DSP settings and AAC writing ran on one PC without a microphone) |
| Linux, JDK 22 and 24 runtimes | not observed |
