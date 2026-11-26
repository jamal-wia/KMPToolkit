# kmptoolkit-audio-player-vlcj — Overview

A desktop (JVM) engine for [`kmptoolkit-audio-player`](../kmptoolkit-audio-player/01-overview.md) built on libVLC
through VLCJ. `createVlcjAudioPlayer()` returns the same `AudioPlayer` as on Android and iOS: the same state flow, the
same volume, mute, repeat, buffering and speed flows, the same `release()` contract. Audio code written in
`commonMain` runs on the desktop without a change, and it plays any format VLC plays.

## What it is, and what it is not

- **A thin adapter.** The engine is the VLCJ *video* engine (`kmptoolkit-video-player-vlcj`) behind the audio module's
  `PlaybackEngine` seam, through the internal artifact `kmptoolkit-audio-player-video-bridge`. The hardened
  native-player code (libVLC discovery, event-thread rules, seek and release races) is shared, not copied. No video
  type and no VLCJ type reaches your compile classpath or this artifact's public API, and no video type is anywhere
  in a `PlayerState.Error.cause` chain. `VlcAudioPlayerException.Unavailable.cause` may be what VLCJ, JNA or libVLC
  reported (an `UnsatisfiedLinkError`, a VLCJ `NativeLibraryMappingException`), for diagnostics only.
- **Opt-in.** The core `kmptoolkit-audio-player` publishes a `jvm` target but ships no desktop engine, so a GPL-licensed
  dependency reaches only an app that adds this artifact.
- **Not a UI.** No window or surface is created.

## Licence: read this first

This artifact is MIT, like the rest of the suite, but it depends on **VLCJ, which is GPL-3.0** (a commercial licence
is sold by its author, Caprica Software). An application that ships this artifact takes on the GPL-3.0 obligations or
needs that commercial licence. libVLC itself is LGPL-2.1+ with some GPL-2.0+ modules; if you bundle VLC, you
distribute it and its licences apply too. Not legal advice. The alternative, `kmptoolkit-audio-player-javafx`, needs
JDK 25 and the OpenJFX runtime (GPL-2.0 with the Classpath Exception) instead.

## At a glance

| | |
|---|---|
| Coordinates | `io.github.jamal-wia:kmptoolkit-audio-player-vlcj` |
| Targets | JVM only |
| Factory | `createVlcjAudioPlayer(config, coroutineContext, vlcArgs, classLoader, assetDirectories)` |
| Probe | `isVlcAudioPlayerAvailable()` (blocks its caller, call it off the UI thread) |
| Typed errors | `VlcAudioPlayerException.Unavailable`, `VlcAudioPlayerException.Playback` |
| Formats | everything VLC 3.x plays |
| Runtime | JDK 21, VLC 3.x installed or bundled, matching the JVM's CPU architecture, no display needed |
| Licence | this artifact MIT; VLCJ GPL-3.0 or commercial |
| Alternative | `kmptoolkit-audio-player-javafx` (JDK 25, OpenJFX, a display, GPL-2.0 with the Classpath Exception) |

## Where to go next

- [`02-getting-started.md`](02-getting-started.md): VLC, the dependency, a first sound.
- [`03-guide.md`](03-guide.md): assets, libVLC arguments, the load deadline, falling back to another engine.
- [`04-api-reference.md`](04-api-reference.md): every public symbol.
- [`05-platform-notes.md`](05-platform-notes.md): finding and shipping VLC, packaging, threading, known limits.
- [`06-testing.md`](06-testing.md): the test tiers, and the real-media run that needs a matching VLC.
