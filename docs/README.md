# Documentation index

This is a learning path, not a reference dump. Read in order the first time; come back to
individual module docs afterward as you need them.

## Read first, once

1. [`00-getting-started.md`](00-getting-started.md) — install the BOM, pull in one module, run a
   working example.
2. [`01-architecture.md`](01-architecture.md) — the principles every module follows, and why: no
   bundled DI, no hardcoded consumer identifiers, no user-facing text, what `@ToolkitInternalApi`
   means, the ABI/semver policy.
3. [`02-platform-setup.md`](02-platform-setup.md) — one-time platform steps shared by several
   modules: Android manifest permissions, `Info.plist` entries, background modes, app-start
   initialization.

## Then, per module you use

Each module has its own `docs/<module>/` folder, numbered in learning order:

| File | Purpose |
|---|---|
| `01-overview.md` | What the module solves, and — just as important — what it explicitly does **not** do |
| `02-getting-started.md` | A minimal working example, five minutes to a compiling result |
| `03-guide.md` | Common scenarios from simple to advanced, error handling, lifecycle |
| `04-api-reference.md` | Every public symbol: signature, contract, thread-safety |
| `05-platform-notes.md` *(if present)* | Android vs. iOS behavior, required permissions/manifest entries |
| `06-testing.md` *(if present)* | Test fixtures the module ships, and how to use them |
| `07-faq.md` *(if present)* | Answers to recurring real questions |
| `07-migrating-to-<major>.md` *(if present)* | Moving from the previous major version: renames, behaviour changes, what carries over |

A module with a substantial extension point may add a page for it — `kmptoolkit-uploader` documents
implementing its storage SPI in [`07-custom-store.md`](kmptoolkit-uploader/07-custom-store.md) and
its built-in HTTP upload executor in
[`08-upload-transport.md`](kmptoolkit-uploader/08-upload-transport.md), and `kmptoolkit-downloader`
documents implementing its transfer SPI in
[`07-background-downloader.md`](kmptoolkit-downloader/07-background-downloader.md).

Start with the module's `01-overview.md` — if what you need doesn't fit that module's stated scope,
check the "What this is not" section for a pointer to the right one instead.

## Available modules

| Module | What it solves | Docs |
|---|---|---|
| `kmptoolkit-logging` | Tag/level logging with pluggable sinks | [`kmptoolkit-logging/`](kmptoolkit-logging/01-overview.md) |
| `kmptoolkit-haptics` | Haptic feedback | [`kmptoolkit-haptics/`](kmptoolkit-haptics/01-overview.md) |
| `kmptoolkit-flashlight` | Camera-torch blink cue | [`kmptoolkit-flashlight/`](kmptoolkit-flashlight/01-overview.md) |
| `kmptoolkit-audio-player` | Audio playback on Android, iOS and desktop, live PCM playback included; [migrating to 7.0](kmptoolkit-audio-player/07-migrating-to-7.md), [to 8.0](kmptoolkit-audio-player/08-migrating-to-8.md) | [`kmptoolkit-audio-player/`](kmptoolkit-audio-player/01-overview.md) |
| `kmptoolkit-audio-player-javafx` | Desktop audio engine (JavaFX) | [`kmptoolkit-audio-player-javafx/`](kmptoolkit-audio-player-javafx/01-overview.md) |
| `kmptoolkit-audio-player-vlcj` | Desktop audio engine (VLCJ) | [`kmptoolkit-audio-player-vlcj/`](kmptoolkit-audio-player-vlcj/01-overview.md) |
| `kmptoolkit-video-player` | Video playback, headless; [migrating to 8.0](kmptoolkit-video-player/07-migrating-to-8.md) | [`kmptoolkit-video-player/`](kmptoolkit-video-player/01-overview.md) |
| `kmptoolkit-video-player-compose` | Video surface and replaceable controls | [`kmptoolkit-video-player-compose/`](kmptoolkit-video-player-compose/01-overview.md) |
| `kmptoolkit-video-player-vlcj` | Desktop video engine (VLCJ) | [`kmptoolkit-video-player-vlcj/`](kmptoolkit-video-player-vlcj/01-overview.md) |
| `kmptoolkit-video-player-javafx` | Desktop video engine (JavaFX) | [`kmptoolkit-video-player-javafx/`](kmptoolkit-video-player-javafx/01-overview.md) |
| `kmptoolkit-audio-recorder` | Live audio capture and recording on Android, iOS and desktop; [migrating to 8.0](kmptoolkit-audio-recorder/07-migrating-to-8.md) | [`kmptoolkit-audio-recorder/`](kmptoolkit-audio-recorder/01-overview.md) |
| `kmptoolkit-audio-recorder-opus` | Opus recording on desktop (JVM) | [`kmptoolkit-audio-recorder-opus/`](kmptoolkit-audio-recorder-opus/01-overview.md) |
| `kmptoolkit-scheduler` | Exact-time one-shot local alarms | [`kmptoolkit-scheduler/`](kmptoolkit-scheduler/01-overview.md) |
| `kmptoolkit-scheduler-ringing` | Alarms that ring until stopped (iOS; Android has the shared types only) | [`kmptoolkit-scheduler-ringing/`](kmptoolkit-scheduler-ringing/01-overview.md) |
| `kmptoolkit-storage` | Key-value storage, plain and encrypted, on Android, iOS and desktop (OS key store or app-supplied key); [migrating to 6.0](kmptoolkit-storage/07-migrating-to-6.md) | [`kmptoolkit-storage/`](kmptoolkit-storage/01-overview.md) |
| `kmptoolkit-files` | File-system primitives for shared code | [`kmptoolkit-files/`](kmptoolkit-files/01-overview.md) |
| `kmptoolkit-logging-overlay` | On-screen log overlay for debug builds | [`kmptoolkit-logging-overlay/`](kmptoolkit-logging-overlay/01-overview.md) |
| `kmptoolkit-permission` | Runtime permissions, special access and roles behind one controller, plus a headless request flow ([migrating to 3.0](kmptoolkit-permission/07-migrating-to-3.md), [to 8.0](kmptoolkit-permission/08-migrating-to-8.md)) | [`kmptoolkit-permission/`](kmptoolkit-permission/01-overview.md) |
| `kmptoolkit-permission-compose` | Compose wiring for the permission flow | [`kmptoolkit-permission-compose/`](kmptoolkit-permission-compose/01-overview.md) |
| `kmptoolkit-biometric` | Biometric authentication gate | [`kmptoolkit-biometric/`](kmptoolkit-biometric/01-overview.md) |
| `kmptoolkit-activity` | The currently resumed Android activity, scoped (Android only) | [`kmptoolkit-activity/`](kmptoolkit-activity/01-overview.md) |
| `kmptoolkit-systembars` | Status and navigation bar control | [`kmptoolkit-systembars/`](kmptoolkit-systembars/01-overview.md) |
| `kmptoolkit-hardware-keys` | Hardware-key policy inside Compose dialog windows (Android) | [`kmptoolkit-hardware-keys/`](kmptoolkit-hardware-keys/01-overview.md) |
| `kmptoolkit-notification` | Local notifications, channels and actions | [`kmptoolkit-notification/`](kmptoolkit-notification/01-overview.md) |
| `kmptoolkit-uploader` | Transactional uploader / offline effect queue | [`kmptoolkit-uploader/`](kmptoolkit-uploader/01-overview.md) |
| `kmptoolkit-uploader-sqldelight` | SQLDelight-backed store for the uploader | [`kmptoolkit-uploader-sqldelight/`](kmptoolkit-uploader-sqldelight/01-overview.md) |
| `kmptoolkit-accelerometer` | Raw accelerometer readings as a cold `Flow` | [`kmptoolkit-accelerometer/`](kmptoolkit-accelerometer/01-overview.md) |
| `kmptoolkit-location` | Device geographic position as typed readings: one-shot fix, continuous updates, geo math, compass heading; [migrating to 6.0](kmptoolkit-location/07-migrating-to-6.md) | [`kmptoolkit-location/`](kmptoolkit-location/01-overview.md) |
| `kmptoolkit-proximity` | Proximity sensor (near/far, event-driven) | [`kmptoolkit-proximity/`](kmptoolkit-proximity/01-overview.md) |
| `kmptoolkit-downloader` | Resumable background-download engine | [`kmptoolkit-downloader/`](kmptoolkit-downloader/01-overview.md) |
| `kmptoolkit-language` | App language selection, a supported-language catalog, and the platform-locale side effect | [`kmptoolkit-language/`](kmptoolkit-language/01-overview.md) |
| `kmptoolkit-language-compose` | Compose wiring for `kmptoolkit-language` | [`kmptoolkit-language-compose/`](kmptoolkit-language-compose/01-overview.md) |
| `kmptoolkit-hijri` | Umm al-Qura (Hijri) date conversion | [`kmptoolkit-hijri/`](kmptoolkit-hijri/01-overview.md) |

Most of these also publish a `-testing` companion artifact holding their test double, documented in
the same folder's `06-testing.md` rather than a folder of their own. `kmptoolkit-activity`,
`kmptoolkit-logging`, `kmptoolkit-logging-overlay`, `kmptoolkit-language`,
`kmptoolkit-language-compose` and `kmptoolkit-hardware-keys` do not: their seams are already
interfaces a test implements directly — see each module's own `04-api-reference.md` for the
four-line fake. Two more ship no double for a reason of their own — `kmptoolkit-uploader-sqldelight`,
whose fixtures are storage-agnostic and already live in `kmptoolkit-uploader-testing`, and
`kmptoolkit-hijri`, where `toHijriDate` is a pure function with no seam to fake: call it in your
test and assert the date. `kmptoolkit-systembars` publishes doubles for both of its controllers —
see its `06-testing.md`. `kmptoolkit-files-testing` ships `FakeFileAccess` (in memory, with fault and crash
injection) and `FileAccessContract` for decorators — see
[`kmptoolkit-files/06-testing.md`](kmptoolkit-files/06-testing.md).

`kmptoolkit-storage-jna` is not in the table above either, and has no folder of its own: it is a backend-only artifact with no public API (adding the dependency is the
whole opt-in), so it is documented as a section of [`kmptoolkit-storage/02-getting-started.md`](kmptoolkit-storage/02-getting-started.md#7-desktop-a-secure-store) and of
[`kmptoolkit-storage/05-platform-notes.md`](kmptoolkit-storage/05-platform-notes.md#desktop). The desktop video engines have folders of their own because they carry public API; this artifact has none.

`kmptoolkit-core` is not in the table above on purpose: it is an internal support artifact that other
modules pull in, not something you add to a build. Its [`docs/kmptoolkit-core/`](kmptoolkit-core/01-overview.md)
folder exists so the marker and the shared lock are documented somewhere, not as a module to learn.

The rest of the suite is on the roadmap — see the root [`README.md`](../README.md) module table and
[`CHANGELOG.md`](../CHANGELOG.md).
