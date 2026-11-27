# kmptoolkit-audio-player-vlcj — Platform notes

JVM only: Windows, macOS and Linux desktops. This page covers the licence, how VLC is found and shipped, and where VLC
behaves differently from the Android, iOS and JavaFX engines. The shared native-player code is the VLCJ video
engine's, so its rules apply here unchanged; see
[`kmptoolkit-video-player-vlcj/05-platform-notes.md`](../kmptoolkit-video-player-vlcj/05-platform-notes.md) for the
full account of discovery, shipping and threading.

## Licence

This artifact is MIT. VLCJ is **GPL-3.0** (or a commercial licence from its author): an app that ships this artifact
meets the GPL-3.0's terms or buys that licence. libVLC is LGPL-2.1+ with some GPL-2.0+ modules, and bundling VLC means
you distribute it. Not legal advice.

## Runtime

- **JDK 21 or newer.**
- **VLC 3.x**, installed or bundled, **of the JVM's CPU architecture**. An Intel (x86-64) VLC cannot be loaded by an arm64
  JVM, and the reverse: `isVlcAudioPlayerAvailable()` is `false` and `prepare` reports `Unavailable`. Not Snap or
  Flatpak VLC: their libraries live inside a sandbox the JVM cannot load from.
- **No display.** libVLC runs headless.
- On JDK 24 and newer, start the JVM with `--enable-native-access=ALL-UNNAMED` to avoid the native-access warning
  (VLCJ reaches libVLC through JNA).

## How VLC is found

On the first `prepare` (or the probe), VLCJ's discovery checks `jna.library.path`, a `vlcj.config` file, `PATH`, then the
OS's standard install location (the registry `InstallDir` on Windows, `/Applications/VLC.app` on macOS, the usual
library directories on Linux), and loads the first libVLC it finds. A success is remembered for the process; a failure
is retried by the next call. Details and the architecture trap are in the video engine's notes linked above.

## Packaging

- **Relying on the user's VLC:** detect with `isVlcAudioPlayerAvailable()` and send the user to videolan.org.
- **Bundling VLC:** ship `libvlc`, `libvlccore` and the `plugins/` directory of a VLC 3.x build for each OS and CPU
  architecture, and point discovery at them (`-Djna.library.path=...`, and `VLC_PLUGIN_PATH` when the plugins are not
  where VLC expects them). On macOS every bundled `.dylib`, plugins included, must be signed with your identity to
  pass notarization.
- **ProGuard or R8:** keep `com.sun.jna.**` and `uk.co.caprica.vlcj.**`. This library's tests do not run a shrunk
  app, so the rule is not verified here.

## Formats

Everything VLC 3.x plays: MP3, AAC/M4A, WAV, AIFF, FLAC, Ogg Vorbis, Opus, raw ADTS, HLS and more, from `file:`, `http:`
and `https:` sources. Which codecs are present depends on the VLC build.

## Behaviour per aspect

| Aspect | VLCJ engine |
|---|---|
| Volume | VLC volume 0..100; the engine never amplifies; mute folds to 0 |
| `RepeatMode.One` | VLC's repeat; a short gap is possible at the wrap |
| Buffering flow | VLC buffering events of the video engine |
| Failure after load | `VlcAudioPlayerException.Playback` |
| Load deadline | the common 30 s; the engine's parse has no timer of its own |
| Speed range | the config's range intersected with `1/32..32` |
| Pitch at speed other than 1 | kept (VLC's scaletempo) |
| Callback thread | VLC's event thread |
| `AudioSource.Asset` | classpath, then `assetDirectories`; a jar entry is copied to a temporary file |
| Cleartext `http://` | allowed |
| Output device | the default device; selection is out of scope |
| Device change or loss | engine behaviour, documented by VLC, not observed by this library |
| Interruptions, media keys | none |
| JVM exit | the engine's threads are daemons; the JVM ends normally |
| Display needed | no |

## Load deadline

The VLCJ engine has no timer while it parses a source, so `AudioPlayerConfig.loadTimeout` is the only bound for a
source VLC neither opens nor rejects; such a load ends as `AudioPlayerLoadTimeoutException`. A source VLC rejects
ends at once as `VlcAudioPlayerException.Playback`.

## Threading

VLC delivers events on its own event thread. The adapter reaches libVLC only through the video engine, which hands calls
to VLCJ's single task thread and never holds a lock VLC's event thread can wait for; releasing the player waits at
most for the one call already inside libVLC. Teardown of a loaded source runs on one daemon thread per engine named
`kmptoolkit-vlcj-teardown`, gone after 5 s idle.

## Known limits

- A temporary copy of a jar asset exists until its source is unloaded.
- An asset copy that never finishes (a class loader stream that blocks for good) keeps its thread until it returns, also after
  its load was cancelled. One engine pins at most 16 threads and all vlcj and JavaFX audio engines of the process together at most 64 (separately
  for asset lookups and for copies; stuck work of a disposed engine counts until it returns), on views that are not
  `Dispatchers.IO`'s own limit, so the application's `Dispatchers.IO` is not starved. Four engines stuck at their share
  exhaust the bound; after that loads queue until the caller cancels or the load timeout ends them.
- A cancelled `prepare` still waits while the libvlc instance is being created (the first `prepare` of an engine, seconds on a cold start): so `prepare` returns, and `loadTimeout` takes effect, only when the creation does. This is one of the two desktop exceptions to "`loadTimeout` bounds `prepare`"; the other is in the [JavaFX engine](../kmptoolkit-audio-player-javafx/05-platform-notes.md#known-issue-part-of-a-load-cannot-be-abandoned). Disposing the engine would otherwise block on the creation; a fix is planned as a follow-up.
- The adapter ignores the picture. An audio player over a file that has video still lets VLC decode it; the cost is not
  measured by this library.
- On macOS, a first access to Desktop or Documents files can raise the system's privacy (TCC) prompt.
- Linux and Windows are not observed by this release's tests. **The real-media tier has not been observed on any
  machine for this release**: the only VLC on the development Mac is x86-64 and the JVM is arm64, so every real-VLC test
  skips there (see [`06-testing.md`](06-testing.md)).
- A seek or `stop()` made at the very end of the source while earlier work waits on VLCJ's task thread can be lost (the
  player reads `PlayerState.Completed`), and under `RepeatMode.One` a seek made as the source wraps can be lost; see the two
  known issues under Threading in
  [`kmptoolkit-video-player-vlcj/05-platform-notes.md`](../kmptoolkit-video-player-vlcj/05-platform-notes.md).
