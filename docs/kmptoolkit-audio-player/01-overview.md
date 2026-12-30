# kmptoolkit-audio-player — Overview

A headless audio player for shared Kotlin code: one `AudioPlayer` interface over
`android.media.MediaPlayer`, `AVFoundation.AVPlayer` and, on the desktop, an opt-in JavaFX or VLC
engine, a typed `PlayerState` flow with the playhead in it, volume, mute, repeat, buffering and
speed as flows of their own, and an explicit release contract.

## The problem it solves

Playing a sound from common code means writing the same thing twice — a native handle, a set of
platform callbacks, a position poller, and a state machine mapping all of it onto something a UI can
render. The two copies then drift, and they drift in the least visible way possible: they behave
identically until the edge case where they do not.

This module writes the state machine **once**, in `commonMain`, and leaves each platform with
nothing but API translation:

```kotlin
val player: AudioPlayer = createAudioPlayer(context)          // androidMain
val player: AudioPlayer = createAudioPlayer()                 // iosMain
val player: AudioPlayer = createJavaFxAudioPlayer()           // jvmMain, from kmptoolkit-audio-player-javafx

player.prepare(AudioSource.Remote("https://example.com/voice.m4a"))
player.play()

player.stateFlow.collect { state: PlayerState ->
    render(progress = state.progress, playing = state.isPlaying)
}

player.release()
```

Everything that has a behavior worth arguing about — when `Playing` becomes `Paused`, what a seek
past the end does, what happens to a call that arrives after teardown — lives above the platform
seam and is covered by common tests. `PlaybackEngine`, the seam itself, has no state of its own.

## What this is **not**

The donor module this was ported from carried a lot that does not belong in a published library.
None of it survived, and the omissions are deliberate:

- **Not a media session, notification, or background-playback stack.** No `MediaSession`, no
  `MediaBrowserService`, no lock-screen controls, no now-playing metadata. `AudioPlayer` handles no `AVAudioSession`
  interruption or route change (the [live player](#live-playback) reports both). Playback continues in the background only as far as the
  platform lets it with no session declared. An app that needs a real background player needs
  Media3 `MediaSession` on Android and its own session handling on iOS — this module deliberately
  does not pretend to be that.
- **Not ExoPlayer/Media3, and no path to it out of the box.** The built-in engines are `MediaPlayer`
  and `AVPlayer`, so adding this module costs a consumer no megabytes of transitive media
  dependency. If you need Media3's format support, DRM, or gapless playback, implement
  `PlaybackEngine` over it yourself and keep this state machine — that is exactly what the interface
  is public for.
- **Not a downloader or a cache.** The donor shipped an `AudioCacheDirectory` that created a folder,
  measured it, and emptied it. It is gone: none of it is playback, the player never called it, and a
  directory-management helper that happens to live in an audio artifact is how a "core" module turns
  into a junk drawer. Download the file with your HTTP client, put it wherever your app keeps files,
  and hand the path over as `AudioSource.File`.
- **Not a recorder.** Playback only. Nothing here asks for `RECORD_AUDIO`, and the library declares
  no permission at all — see [`05-platform-notes.md`](05-platform-notes.md).
- **Not a mixer.** One instance plays one source. Two overlapping sounds means two players, and
  what happens when both play at once is the platform's mixing behavior, not something this module
  arbitrates.
- **Not a UI, and no user-facing text.** `PlayerState.Error` carries a `Throwable`, never a sentence.
  What that failure looks like on screen, and in which language, is the consuming app's decision.
- **Not a DI module.** No Koin, no Hilt. The donor shipped three `AudioPlayerModule` files; the
  public API here is an interface plus a factory function you wrap in whatever container you already
  use.
- **Not a place to race your own calls.** Drive one player from one thread. Internally every
  transition is serialized — your calls, the player's position poll and the platform's events — so a
  poll can never overwrite `Paused` or `Completed`, and `release()` cannot double-free; but the order
  in which `play()` and `seekTo()` from two threads apply is theirs to decide, not yours.

## Live playback

Besides files and URLs, the module plays PCM the app pushes, through a separate `LiveAudioPlayer`: a bounded queue,
a start threshold, underrun reporting, `drain` and `flush`. It works on Android, iOS and desktop without an engine
artifact, and can run next to a recording of `kmptoolkit-audio-recorder`. See
[`03-guide.md`](03-guide.md#live-playback).

## Desktop

The types (`AudioPlayer`, `PlayerState`, `AudioSource`, `AudioPlayerConfig`, `PlaybackEngine`,
`createAudioPlayer(engine)`) also publish a `jvm` target, so a shared module that takes an `AudioPlayer`
compiles for desktop. The core ships **no** desktop engine, for the reason the video player does not:
every desktop engine carries its own licence and its own runtime requirement, and the MIT core must
not make a consumer inherit either. The app picks one engine artifact, once, at its root:

| Artifact | Factory | Needs | Licence | Formats |
|---|---|---|---|---|
| `kmptoolkit-audio-player-javafx` | `createJavaFxAudioPlayer()` | the OpenJFX jars for the OS, JDK 25 at runtime, a display | OpenJFX is GPL-2 + Classpath Exception | MP3, AAC/M4A, WAV, AIFF, HLS (not Ogg, Opus, FLAC or raw ADTS `.aac`) |
| `kmptoolkit-audio-player-vlcj` | `createVlcjAudioPlayer()` | an installed VLC 3.x of the JVM's CPU architecture, JDK 21 | vlcj is GPL-3 (or commercial) | everything VLC plays |

Both are JVM-only and thin: each is an adapter over the matching desktop video engine, so the audio
player inherits an engine that is already hardened. On JDK 21 to 24 use the vlcj engine; JavaFX needs
JDK 25. A missing runtime is not an exception at creation: the factories touch no native code, and the
first `prepare` ends in `PlayerState.Error` holding the engine's own typed exception. See
[`02-getting-started.md`](02-getting-started.md#desktop) for the setup and
[`05-platform-notes.md`](05-platform-notes.md#desktop) for what differs from the phones.

Desktop has no media keys, no now-playing integration and no output-device selection; those stay
non-goals, as on mobile.

## What you get

| Type | Role |
|---|---|
| `AudioPlayer` | The interface: state and position flows, the transport controls, volume, mute, repeat, speed, buffering, `release()`/`close()` |
| `PlayerState` | `Idle`, `Preparing`, `Ready`, `Playing`, `Paused`, `Completed`, `Error(cause)` |
| `AudioSource` | `Asset`, `File`, `Remote` — where the bytes live |
| `AudioPlayerConfig` | Polling interval, playback-speed bounds and the load deadline (`loadTimeout`) |
| `RepeatMode` | `Off` or `One`: what happens at the end of the source |
| `AudioPlayerLoadTimeoutException` | The `PlayerState.Error` cause when a load outlasts `loadTimeout` |
| `volumeFlow`, `isMutedFlow`, `repeatModeFlow`, `isBufferingFlow`, `playbackSpeedFlow` | Observable settings and stall state of the player |
| `PlaybackEngine` | The platform seam; implement it to bring your own backend |
| `LiveAudioPlayer`, `createLiveAudioPlayer(...)` | Playback of PCM the app pushes, see [Live playback](#live-playback) |
| `createAudioPlayer(...)` | Factory — `Context` on Android, bundle options on iOS, `createJavaFxAudioPlayer` / `createVlcjAudioPlayer` on the desktop |

## When to use it

Use it when shared code needs to play a sound, a voice message, or a track, and the surrounding app
should not have to care which platform it is on: a chat feature playing voice notes, a language app
playing pronunciation, a UI playing short cues.

If you need background playback with lock-screen controls, reach for Media3 and its iOS counterpart
directly — you would end up fighting this module's deliberate lack of a media session.

## Read next

- [`02-getting-started.md`](02-getting-started.md) — a working player in five minutes
- [`03-guide.md`](03-guide.md) — lifecycle, error handling, seeking, custom engines
- [`04-api-reference.md`](04-api-reference.md) — every public symbol and its contract
- [`05-platform-notes.md`](05-platform-notes.md) — permissions, cleartext HTTP, audio sessions, desktop
- [`06-testing.md`](06-testing.md) — testing your code against `AudioPlayer` without a device
- [`07-migrating-to-7.md`](07-migrating-to-7.md) — what changes for code written against 6.x
