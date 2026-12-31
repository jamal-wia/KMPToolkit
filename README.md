<!-- Favicon / badges: fill in the Maven Central badge URL once the first module is released. -->

# KMPToolkit

A collection of small, independent Kotlin Multiplatform libraries (Android + iOS) — haptics,
audio record/playback, local scheduling, secure key-value storage,
permissions, notifications, raw accelerometer readings, and a database-agnostic transactional
uploader. Each module is published as its own artifact — take only what you need — and the whole
suite is released together on a single version, so two KMPToolkit artifacts on one classpath can
never come from different releases.

[![Maven Central](https://img.shields.io/maven-central/v/io.github.jamal-wia/kmptoolkit-bom)](https://central.sonatype.com/namespace/io.github.jamal-wia)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
![Kotlin Multiplatform](https://img.shields.io/badge/kotlin-multiplatform-7F52FF)
![Android](https://img.shields.io/badge/platform-android-3DDC84)
![iOS](https://img.shields.io/badge/platform-ios-black)

## Why small modules instead of one library

Every artifact solves exactly one problem and depends on as few others as possible. You add
`kmptoolkit-haptics` without pulling in an uploader engine, a notification system, or Compose. See
[`docs/01-architecture.md`](docs/01-architecture.md) for the principles every module follows (no
bundled DI framework, no hardcoded consumer identifiers, no user-facing text) and why.

## Modules

| Artifact | What it solves | Depends on | Status | Docs |
|---|---|---|---|---|
| `kmptoolkit-bom` | Pins every artifact below to one version — import this first | — | Available | [install](#installation) |
| `kmptoolkit-logging` | Minimal tag/level logging interface + pluggable sinks, zero dependencies. Also publishes `jvm`, with a standard-error sink, for code shared with desktop | — | Available | [docs](docs/kmptoolkit-logging/01-overview.md) |
| `kmptoolkit-haptics` | Haptic feedback, with the outcome reported rather than thrown | — | Available | [docs](docs/kmptoolkit-haptics/01-overview.md) |
| `kmptoolkit-haptics-testing` | `RecordingHapticFeedback` double, for `testImplementation` | `haptics` | Available | [docs](docs/kmptoolkit-haptics/06-testing.md) |
| `kmptoolkit-flashlight` | Camera-torch blink cue, with the outcome degraded to a no-op rather than thrown | — | Available | [docs](docs/kmptoolkit-flashlight/01-overview.md) |
| `kmptoolkit-flashlight-testing` | `RecordingFlashlight` double, for `testImplementation` | `flashlight` | Available | [docs](docs/kmptoolkit-flashlight/06-testing.md) |
| `kmptoolkit-audio-player` | Audio playback (`MediaPlayer` / `AVPlayer`) behind a pluggable engine: state, position, volume, mute, repeat, buffering, observable speed and a load deadline, plus a live player for PCM the app pushes. Also publishes `jvm`; the desktop engines are separate artifacts | `core` | Available | [docs](docs/kmptoolkit-audio-player/01-overview.md) |
| `kmptoolkit-audio-player-testing` | `FakePlaybackEngine` and `FakeLiveAudioPlayer`, for `testImplementation`. Also publishes `jvm` | `audio-player` | Available | [docs](docs/kmptoolkit-audio-player/06-testing.md) |
| `kmptoolkit-audio-player-javafx` | Desktop (JVM-only) audio engine on JavaFX Media — MP3, AAC/M4A, WAV, AIFF, HLS; nothing to install beyond OpenJFX. OpenJFX is GPL-2 + Classpath Exception; JDK 25 | `audio-player`, `audio-player-video-bridge`, `video-player-javafx` | Available | [docs](docs/kmptoolkit-audio-player-javafx/01-overview.md) |
| `kmptoolkit-audio-player-vlcj` | Desktop (JVM-only) audio engine on VLCJ — any format VLC plays. VLCJ is **GPL-3**; VLC 3.x matching the JVM's architecture must be installed | `audio-player`, `audio-player-video-bridge`, `video-player-vlcj` | Available | [docs](docs/kmptoolkit-audio-player-vlcj/01-overview.md) |
| `kmptoolkit-video-player` | Headless video playback (Media3 ExoPlayer / `AVPlayer`) behind a pluggable engine: state, position, buffering, picture size, volume, mute, repeat. Also publishes `jvm`; the desktop engine is a separate artifact | `core` | Available | [docs](docs/kmptoolkit-video-player/01-overview.md) |
| `kmptoolkit-video-player-testing` | `FakeVideoPlaybackEngine`, for `testImplementation`. Also publishes `jvm` | `video-player` | Available | [docs](docs/kmptoolkit-video-player/06-testing.md) |
| `kmptoolkit-video-player-compose` | Compose surface (`VideoPlayerSurface`) and a `VideoPlayer` with ready-made controls whose every part can be replaced or restyled. Also publishes `jvm` | `video-player` | Available | [docs](docs/kmptoolkit-video-player-compose/01-overview.md) |
| `kmptoolkit-video-player-vlcj` | Desktop (JVM-only) video engine on VLCJ — any format VLC plays. VLCJ is **GPL-3**; VLC must be installed | `video-player` | Available | [docs](docs/kmptoolkit-video-player-vlcj/01-overview.md) |
| `kmptoolkit-video-player-javafx` | Desktop (JVM-only) video engine on JavaFX Media — nothing to install, fewer formats. OpenJFX is GPL-2 + Classpath Exception | `video-player` | Available | [docs](docs/kmptoolkit-video-player-javafx/01-overview.md) |
| `kmptoolkit-audio-recorder` | Live capture (microphone, and device audio where the platform allows) to any mix of chunk stream, WAV, FLAC/AAC/Opus files, level and monitoring, with pause, pre-roll, splitting, typed errors and an `Interrupted` state; codecs differ per platform. Also publishes `jvm` | `core`, `files` | Available | [docs](docs/kmptoolkit-audio-recorder/01-overview.md) |
| `kmptoolkit-audio-recorder-opus` | Opus files on desktop (JVM-only), through the pure-Java Concentus encoder (BSD-3): pass `OpusEncoding` to `createAudioRecorder`. Android and iOS need nothing | `audio-recorder` | Available | [docs](docs/kmptoolkit-audio-recorder-opus/01-overview.md) |
| `kmptoolkit-audio-recorder-testing` | `FakeAudioRecorder`, `createTestAudioRecorder` with scripted input, and `FakeAudioInputs`, for `testImplementation`. Also publishes `jvm` | `audio-recorder` | Available | [docs](docs/kmptoolkit-audio-recorder/06-testing.md) |
| `kmptoolkit-scheduler` | Exact-time one-shot local alarms and alarm clocks | `core` (iOS) | Available | [docs](docs/kmptoolkit-scheduler/01-overview.md) |
| `kmptoolkit-scheduler-testing` | `RecordingAlarmScheduler` double, for `testImplementation` | `scheduler` | Available | [docs](docs/kmptoolkit-scheduler/06-testing.md) |
| `kmptoolkit-scheduler-ringing` | Alarms that ring until stopped, with stop and snooze: Android foreground service, iOS AlarmKit | `scheduler`, `core` | Available | [docs](docs/kmptoolkit-scheduler-ringing/01-overview.md) |
| `kmptoolkit-scheduler-ringing-testing` | `FakeAlarmRinging`, for `testImplementation` | `scheduler-ringing` | Available | [docs](docs/kmptoolkit-scheduler-ringing/06-testing.md) |
| `kmptoolkit-storage` | Key-value storage, plain and encrypted, with a main-safe `suspend` API, typed `Int`/`Long`/`Boolean` accessors and a stable device id. Encrypted stores share one hierarchy (`EncryptedKeyValueStorage`, `SecureStorageProtection`) that says who holds the key, and fail with typed errors (`AccessDenied`, `Unsupported`, `InvalidValue`). Android: Keystore options (StrongBox, unlocked-device key, time-bound user authentication), `androidKeySecurityLevel()` and a versioned secure envelope. iOS: Keychain options (access group, iCloud synchronizable, user presence). Also publishes `jvm`: a properties-file store, desktop secure storage (macOS Keychain, Windows DPAPI, Linux Secret Service; JDK 22+ without a native dependency; only the macOS key store has been run on a real OS, the Windows and Linux ones are tested through fakes, see the [platform notes](docs/kmptoolkit-storage/05-platform-notes.md#desktop)) and an app-key encrypted store (passphrase or raw key), for code shared with desktop | `core`, `files` (`jvm`) | Available | [docs](docs/kmptoolkit-storage/01-overview.md) |
| `kmptoolkit-storage-jna` | Optional JNA binding that lets desktop secure storage run on JDK 21 (a bridge: deprecated once the desktop baseline reaches JDK 22; no public API). `jvm` only | `storage`, `core` | Available | [docs](docs/kmptoolkit-storage/05-platform-notes.md#desktop) |
| `kmptoolkit-storage-testing` | `InMemoryKeyValueStorage`: a map-backed `SecureKeyValueStorage` fake with a shareable `Backing` (restart or second process), one-shot and sticky failure knobs, `protection` and `ensureKey`, safe from parallel threads, for `testImplementation`. Also publishes `jvm` | `storage` | Available | [docs](docs/kmptoolkit-storage/06-testing.md) |
| `kmptoolkit-files` | File-system primitives for shared code: atomic durable writes, an in-place writer handle (`openWriter`), bounded reads, safe recursive delete, leftover sweeps, per-key coroutine locks, path and file-name rules including Windows, app directories with backup exclusion, owner-only files and directories (`ownerOnly`); typed errors instead of throws. Also publishes `jvm`, for code shared with desktop | `core` | Available | [docs](docs/kmptoolkit-files/01-overview.md) |
| `kmptoolkit-files-testing` | `FakeFileAccess` (in memory, with fault and crash injection, records owner-only creation with `isOwnerOnly`) and `FileAccessContract`, for `testImplementation` | `files` | Available | [docs](docs/kmptoolkit-files/06-testing.md) |
| `kmptoolkit-biometric` | Biometric gate with typed outcomes, an enrolment shortcut whose launch you can customise, and opt-in weak-tier / single-attempt checks; prompt copy is yours | `activity` (Android) | Available | [docs](docs/kmptoolkit-biometric/01-overview.md) |
| `kmptoolkit-biometric-testing` | `ScriptedBiometricGate`, for `testImplementation` | `biometric` | Available | [docs](docs/kmptoolkit-biometric/06-testing.md) |
| `kmptoolkit-permission` | One `PermissionController` for every grant: 16 permissions both platforms have (notifications, microphone, camera, location, photos, contacts, calendar, motion, Bluetooth, NFC, …) plus notification channels, Android runtime permissions, special accesses, roles and device admins, and iOS tracking, speech, reminders, Focus and alarms — with a status that tells limited, restricted and unavailable apart from a refusal, batch requests, observation, a headless flow that stops at each moment the app should explain (refusal, settings, partial grant, a service, NFC or a notification channel switched off, missing hardware) and says why it ended, and on iOS a temporary full-accuracy request for a user who chose approximate location | `core`, `logging`, `storage` (Android), `activity` (Android) | Available | [docs](docs/kmptoolkit-permission/01-overview.md) |
| `kmptoolkit-permission-testing` | `FakePermissionController`, for `testImplementation` | `permission` | Available | [docs](docs/kmptoolkit-permission/06-testing.md) |
| `kmptoolkit-permission-compose` | Compose wiring for `kmptoolkit-permission`: a flow that survives recreation and refreshes on resume, and a host that calls your own explanation UI. Android and iOS | `permission` | Available | [docs](docs/kmptoolkit-permission-compose/01-overview.md) |
| `kmptoolkit-notification` | Local notifications, channels, actions, and the notification a foreground service starts with | `permission` | Available | [docs](docs/kmptoolkit-notification/01-overview.md) |
| `kmptoolkit-notification-testing` | `RecordingNotifier`, for `testImplementation` | `notification` | Available | [docs](docs/kmptoolkit-notification/06-testing.md) |
| `kmptoolkit-uploader` | Transactional uploader engine (storage-agnostic), with `UploadHandler` — which hands the app the server's response (status, headers, body) — and built-in background HTTP upload transports on Android (WorkManager) and iOS (background `NSURLSession`) | `logging`, `files` | Available | [docs](docs/kmptoolkit-uploader/01-overview.md) |
| `kmptoolkit-uploader-testing` | `InMemoryUploaderStore`, `UploaderStoreContract`, `FakeUploader`, `RecordingUploadTransport`, for `testImplementation` | `uploader` | Available | [docs](docs/kmptoolkit-uploader/06-testing.md) |
| `kmptoolkit-uploader-sqldelight` | SQLDelight-backed `UploaderStore`, the reference SPI implementation | `uploader` | Available | [docs](docs/kmptoolkit-uploader-sqldelight/01-overview.md) |
| `kmptoolkit-location` | Device geographic position as typed readings (a fix with its accuracy, or a typed reason it is unavailable): one-shot fix and continuous updates with per-call options, service-enabled check and re-enable prompt, validated coordinates and geo math (distance, bearing, bounds), a compass `HeadingProvider`, and an Android/iOS platform layer. Also publishes `jvm`, where the providers answer `UNSUPPORTED` and the geo math is real | `core`, `logging` (Android, iOS), `activity` (Android) | Available | [docs](docs/kmptoolkit-location/01-overview.md) |
| `kmptoolkit-location-testing` | `FakeLocationProvider`, `FakeHeadingProvider` and `fakeFix`, for `testImplementation`. Also publishes `jvm` | `location` | Available | [docs](docs/kmptoolkit-location/06-testing.md) |
| `kmptoolkit-proximity` | Proximity sensor (`ProximitySensor` + `ProximityRule`) | — | Available | [docs](docs/kmptoolkit-proximity/01-overview.md) |
| `kmptoolkit-proximity-testing` | `FakeProximitySensor` double, for `testImplementation` | `proximity` | Available | [docs](docs/kmptoolkit-proximity/06-testing.md) |
| `kmptoolkit-downloader` | Resumable background-download engine (transfer-agnostic) | `logging`, `files` | Available | [docs](docs/kmptoolkit-downloader/01-overview.md) |
| `kmptoolkit-downloader-testing` | `FakeDownloader`, `FakeDownloaderStorage`, for `testImplementation` | `downloader` | Available | [docs](docs/kmptoolkit-downloader/06-testing.md) |
| `kmptoolkit-activity` | Scoped access to the currently resumed `Activity`, with no getter to leak through and a predicate deciding which activities count; plus `SystemScreenLauncher`, which decides the task a system screen opened by another module lands in. The one **Android-only** module: there is no iOS counterpart to an Activity | — | Available | [docs](docs/kmptoolkit-activity/01-overview.md) |
| `kmptoolkit-systembars` | Compose system-bar control with per-axis ownership, optional pixel-sampled auto icon styling, and a keep-screen-awake primitive. Also publishes `jvm`, so a UI tree shared with desktop still compiles | `activity` (Android), `core` (iOS) | Available | [docs](docs/kmptoolkit-systembars/01-overview.md) |
| `kmptoolkit-hardware-keys` | Keeps an app's hardware-key policy (volume and other keys) in force inside Compose dialog windows and sheets on Android, where the Activity's key handling cannot reach. Compose; no-op on iOS; also publishes `jvm` | `logging` (Android) | Available | [docs](docs/kmptoolkit-hardware-keys/01-overview.md) |
| `kmptoolkit-systembars-testing` | `RecordingSystemBarsController` / `RecordingScreenWakeLockController` doubles, for `testImplementation` | `systembars` | Available | [docs](docs/kmptoolkit-systembars/06-testing.md) |
| `kmptoolkit-logging-overlay` | Compose in-app log overlay (debug builds only) | `logging` | Available | [docs](docs/kmptoolkit-logging-overlay/01-overview.md) |
| `kmptoolkit-accelerometer` | Raw accelerometer readings as a cold `Flow`, m/s² on both platforms | — | Available | [docs](docs/kmptoolkit-accelerometer/01-overview.md) |
| `kmptoolkit-accelerometer-testing` | `ScriptedAccelerometer` double, for `testImplementation` | `accelerometer` | Available | [docs](docs/kmptoolkit-accelerometer/06-testing.md) |
| `kmptoolkit-language` | App language selection (`AppLanguageHolder`), a supported-language catalog you populate, and the platform-locale side effect — including the Android `Application` wiring that keeps a chosen language from reverting. Also publishes `jvm`, for code shared with desktop | — | Available | [docs](docs/kmptoolkit-language/01-overview.md) |
| `kmptoolkit-language-compose` | Compose wiring (`AppLocale`, `mirrorOnRtl`/`mirrorOnLtr`) for `kmptoolkit-language`. Also publishes `jvm` | `language` | Available | [docs](docs/kmptoolkit-language-compose/01-overview.md) |
| `kmptoolkit-hijri` | Umm al-Qura date conversion: `LocalDate.toHijriDate()`. Also publishes `jvm` | — | Available | [docs](docs/kmptoolkit-hijri/01-overview.md) |

### Internal support artifacts

`kmptoolkit-core` (Android, iOS, `jvm`) is published and on the BOM but is not in the table above:
it is an internal support artifact holding what several modules share (`@ToolkitInternalApi`, the
`StateMachineLock` the players and the recorder use, and the iOS `SharedIdleTimer` that the wake lock
and the video surfaces share, the shared iOS audio session and engine, the Android audio owners and the desktop
audio host). Modules pull it in transitively — do not
depend on it directly, and expect no compatibility promise from it, with one exception: the public
opt-in marker `@ToolkitInheritanceApi`, which a consumer references only to opt in to implementing
`AudioPlayer`, `VideoPlayer` or `VideoControlsScope`. See
[`docs/kmptoolkit-core/`](docs/kmptoolkit-core/01-overview.md).

`kmptoolkit-audio-player-video-bridge` (`jvm` only) is the other internal artifact: the adapter that lets
`kmptoolkit-audio-player-javafx` and `-vlcj` drive the desktop video engines. It is published so that the two
engine artifacts resolve, is reached only through them, and carries no compatibility promise.

See [`docs/README.md`](docs/README.md) for the full documentation index and the recommended reading
order.

## Installation

From 8.1.0, every Android artifact of the suite requires your app and libraries to compile with SDK 37.1 or newer
([how to set it](docs/02-platform-setup.md#compilesdk)).

Add the BOM to align every module on one version, then pull in only what you use:

```kotlin
// build.gradle.kts of your shared module
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.platform("io.github.jamal-wia:kmptoolkit-bom:<version>"))
            implementation("io.github.jamal-wia:kmptoolkit-logging")
        }
    }
}
```

> KMP module resolution needs `platform()` at every source set that declares the dependency, not
> just `commonMain` — see [KT-58759](https://youtrack.jetbrains.com/issue/KT-58759) if a version
> fails to resolve on a specific target.

## Quick start

```kotlin
class UserRepository(private val loggerFactory: LoggerFactory) {
    private val log = loggerFactory.logger("UserRepository")

    suspend fun loadUsers(): List<User> {
        log.i { "loading users" }
        return emptyList()
    }
}

// production
val repository = UserRepository(createLoggerFactory())
```

See [`docs/00-getting-started.md`](docs/00-getting-started.md) for a from-scratch walkthrough, and
each module's own `docs/<module>/02-getting-started.md` for a runnable example.

## Read next

- [`docs/README.md`](docs/README.md) — full documentation index and recommended reading order
- [`docs/01-architecture.md`](docs/01-architecture.md) — cross-cutting principles and why they exist
- [`CHANGELOG.md`](CHANGELOG.md) — release history
- [`CONTRIBUTING.md`](CONTRIBUTING.md) — how to contribute
- [`LICENSE`](LICENSE) — MIT
