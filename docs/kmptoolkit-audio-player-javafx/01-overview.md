# kmptoolkit-audio-player-javafx — Overview

A desktop (JVM) engine for [`kmptoolkit-audio-player`](../kmptoolkit-audio-player/01-overview.md) built on JavaFX Media.
`createJavaFxAudioPlayer()` returns the same `AudioPlayer` as on Android and iOS: the same state flow, the same
volume, mute, repeat, buffering and speed flows, the same `release()` contract. Audio code written in `commonMain`
runs on the desktop without a change.

## What it is, and what it is not

- **A thin adapter.** The engine is the JavaFX *video* engine (`kmptoolkit-video-player-javafx`) behind the audio
  module's `PlaybackEngine` seam, through the internal artifact `kmptoolkit-audio-player-video-bridge`. The hardened
  native-player code (the JavaFX thread queue, speed and seek rules, release races) is shared, not copied. No video
  type reaches your compile classpath or your `PlayerState.Error.cause`.
- **Opt-in.** The core `kmptoolkit-audio-player` publishes a `jvm` target but ships no desktop engine, so a GPL-licensed
  runtime reaches only an app that adds this artifact.
- **Not a UI.** No JavaFX window or node is ever created.

## At a glance

| | |
|---|---|
| Coordinates | `io.github.jamal-wia:kmptoolkit-audio-player-javafx` |
| Targets | JVM only |
| Factory | `createJavaFxAudioPlayer(config, coroutineContext, classLoader, assetDirectories)` |
| Probe | `isJavaFxAudioPlayerAvailable()` (blocks its caller, call it off the UI thread) |
| Typed error | `JavaFxAudioPlayerException.RuntimeUnavailable` |
| Formats | MP3, AAC/M4A, WAV, AIFF, HLS (not Ogg, Opus, FLAC or raw ADTS `.aac`) |
| Runtime | JDK 25, OpenJFX 27+ added by the app per OS, a display |
| Licence | this artifact MIT; OpenJFX GPL-2.0 with the Classpath Exception, supplied by the app |
| Alternative | `kmptoolkit-audio-player-vlcj` (JDK 21, VLC, all VLC formats, GPL-3) |

## Where to go next

- [`02-getting-started.md`](02-getting-started.md): the dependency, the OpenJFX runtime, a first sound.
- [`03-guide.md`](03-guide.md): assets, the load deadline, falling back to another engine.
- [`04-api-reference.md`](04-api-reference.md): every public symbol.
- [`05-platform-notes.md`](05-platform-notes.md): licence, JDK, threading, per-OS behaviour, known limits.
- [`06-testing.md`](06-testing.md): the test tiers and the real-media run.
