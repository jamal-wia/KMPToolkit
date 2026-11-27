# kmptoolkit-audio-player-javafx — Platform notes

## Licence

This artifact is MIT, like the rest of the suite. What it needs at runtime, OpenJFX (`javafx-base`, `javafx-graphics`,
`javafx-media`), is **GPL-2.0 with the Classpath Exception**: linking it does not put your application under the GPL,
but you meet the GPL's terms for OpenJFX itself if you redistribute it (ship its licence, offer its source).
`javafx-media`'s natives include third-party components (a trimmed GStreamer, LGPL) listed in OpenJFX's legal notices.
OpenJFX is not a dependency of this artifact, so neither the licence nor the jars reach an app that does not add it.
Not legal advice.

## Runtime

- **JDK 25 or newer** (OpenJFX 27 is compiled with `--release 25`; the suite's desktop baseline is JDK 21, which is why
  `kmptoolkit-audio-player-vlcj` exists).
- **OpenJFX 27 or newer**, per OS: see [`02-getting-started.md`](02-getting-started.md).
- **A display.** The toolkit needs a graphics environment although no window opens. Headless, the engine reports
  `RuntimeUnavailable`.
- On JDK 24 and newer, start the JVM with `--enable-native-access=ALL-UNNAMED` to avoid the native-access warning.
- Packaging: jpackage/jlink need the OpenJFX classifiers of the target OS. A shrinker (ProGuard) must keep the OpenJFX
  media classes (`javafx.**`); this library's tests do not run a shrunk app, so the rule is not verified here.

## Formats

| Container | Audio |
|---|---|
| MP3, WAV, AIFF, M4A | MP3, PCM, AAC |
| HLS (`.m3u8`) | AAC, MP3 |

Not Ogg, Opus, FLAC or a raw ADTS `.aac`. Protocols: `file:`, `http:`, `https:`, `jar:`. Decoding is done by the OS:
macOS AVFoundation, Windows Media Foundation, Linux the system's FFmpeg libraries (`libavcodec`/`libavformat`; a Linux
whose libavcodec major version OpenJFX does not support, JDK-8318047, cannot play). **Linux is not observed by this
release's tests.**

## Behaviour per aspect

| Aspect | JavaFX engine |
|---|---|
| Volume | `MediaPlayer.volume` 0..1; mute folds to 0 |
| `RepeatMode.One` | `cycleCount = INDEFINITE`; no `Completed` while looping |
| Buffering flow | `STALLED` of the video engine |
| Failure after load | `MediaException` from the engine |
| Load deadline | the common 30 s; the engine's own ready timer is disabled |
| Speed range | the config's range intersected with `0..8` |
| Pitch at speed other than 1 | not documented by OpenJFX and not measured by this library |
| Callback thread | the FX application thread |
| `AudioSource.Asset` | classpath, then `assetDirectories`; jar entries play through `jar:` |
| Cleartext `http://` | allowed |
| Output device | the default device when playback starts; no API |
| Device change or loss | engine behaviour, not observed by this library; known OpenJFX history: JDK-8264737 (Windows default-device change) |
| Interruptions, media keys | none |
| JVM exit | `JavaFX-KeepAlive` keeps the JVM alive |

## Load deadline and silent sources

The engine's own ready timer is disabled (`readyTimeoutMs = Long.MAX_VALUE`), so `AudioPlayerConfig.loadTimeout` is the
bound for a source JavaFX neither opens nor rejects. That happens on macOS for a file JavaFX starts to parse but cannot
decode and for an `https` source whose TLS handshake fails; such a load ends as `AudioPlayerLoadTimeoutException` after
`loadTimeout`, and never with `Duration.INFINITE`. A toolkit exit during a load is different: the engine watches for it and
reports `RuntimeUnavailable` at once. Do not pass `Duration.INFINITE` with this engine.

## Known issue: part of a load cannot be abandoned

The asset lookup is asked once and can be abandoned. The steps JavaFX needs after it cannot: the first start of the
toolkit, the engine's check of a `File` source (a hung file system), and the probe that opens the media. A cancelled
`prepare` or `loadTimeout` does not end them early: `prepare` returns when they do (the toolkit start is bounded by its
own start timeout, about 10 s; a hung file system has no bound). They run on `Dispatchers.IO`, so an application that
keeps that dispatcher full also delays them. The same holds for the availability probe, which blocks its caller. This is one of the
two desktop exceptions to "`loadTimeout` bounds `prepare`"; the other is the creation of the libvlc instance in the
[VLCJ engine](../kmptoolkit-audio-player-vlcj/05-platform-notes.md#known-limits).

## Threading

- The first `prepare` (or the probe) starts the toolkit if nothing has, which can take up to 10 s; `prepare` does it off
  the calling thread. The toolkit is process-wide: `release()` frees the player, not the toolkit.
- Every `MediaPlayer` call runs on the FX application thread in the order it was made; position and duration are cached
  there, so polling never blocks.
- For remote sources `Media(uri)` runs `Locator.init()` on its own daemon thread; after a remote load that timed out or
  was cancelled, OpenJFX may keep that daemon thread and its HTTP connection for up to 5 minutes per attempt (its own
  `Locator` timeouts, up to 5 attempts). This does not keep the JVM alive or block the player.

## Known limits

- Seeks snap to a keyframe on macOS, and playback starts up to about 1 s after `play()`.
- A speed change at a loop wrap is delayed (macOS starts each cycle at normal speed).
- A `Media` keeps its file open until it is garbage collected; the descriptor is not closed by `release()`.
- On macOS, a first access to Desktop or Documents files can raise the system's privacy (TCC) prompt.
- The rules of the shared native-player code (resume at speed, the freeze windows) are those of the video engine; see
  [`kmptoolkit-video-player-javafx/05-platform-notes.md`](../kmptoolkit-video-player-javafx/05-platform-notes.md).
- A seek or `stop()` made while the end of the clip is already waiting on the FX application thread can be lost: the player
  reads `PlayerState.Completed`. On a looping clip a seek made as it wraps can be undone by the restart, or leave the clip at
  normal speed until the next wrap (see "Known issue: a seek or stop made as the clip reaches its end can be lost" in
  [`kmptoolkit-video-player-javafx/05-platform-notes.md`](../kmptoolkit-video-player-javafx/05-platform-notes.md)).
- On macOS, replaying a finished track at a speed other than 1 (`play()` or `replay()` from `Completed`, or `stop()` then
  `play()`) can leave the player `Playing` with the playhead at 0, mostly on MP3 (about one replay in five at 1.5x and 2x in
  our measurement); a `seekTo` of the current position recovers it.
- An `http:` M4A from a server without byte-range support is a silent source (seen on macOS): the load ends by
  `loadTimeout`.
