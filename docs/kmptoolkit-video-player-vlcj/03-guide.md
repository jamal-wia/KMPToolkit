# kmptoolkit-video-player-vlcj — Guide

The player you get from `createVlcjVideoPlayer()` follows the shared `VideoPlayer` contract — see
the core module's [`03-guide.md`](../kmptoolkit-video-player/03-guide.md) for states, transport,
settings and lifecycle. This page covers only what VLC adds, limits or does differently.

## Sources

### `VideoSource.File`

Played in place. A path that does not exist, is a directory, or cannot be read fails the prepare
with `java.io.FileNotFoundException` before VLC is involved; a file VLC cannot demux fails it with
`VlcPlaybackException`.

### `VideoSource.Asset` — classpath resources

On desktop an asset is a **classpath resource**: `VideoSource.Asset("video/intro.mp4")` looks up
`video/intro.mp4` (a leading `/` is ignored) through the thread's context class loader, falling back
to the library's own. Put the file under
the resources folder of the source set that builds the desktop app (`src/jvmMain/resources/`, or
`src/desktopMain/resources/` when the target is named `desktop`, `src/main/resources/` in a plain JVM project) and it
is on the classpath.

An asset path that names a directory is not checked up front: VLC is asked to open it and the
prepare fails with `VlcPlaybackException` (no playable track).

VLC can only open real files, so:

- run from a build directory (Gradle `run`, the IDE), the resource *is* a file and is opened in
  place;
- packed into a jar (a distributable), it is **copied to a temporary file** for as long as that
  source stays loaded, then deleted — on the next `prepare`, on `unload`, on `release`, and in the
  worst case at JVM exit. The copy keeps the asset's extension (so libvlc can tell the container) when it is
  plain, 1 to 16 letters, digits, `_` or `-`; any other extension is replaced by `.tmp`.

Any name the file system accepts plays, including one with a character outside the Basic Multilingual Plane (an
emoji): the JDK's class loader encodes such a name one UTF-16 surrogate at a time, which is not valid UTF-8, and
the resolver joins the pairs again before it opens the file or the jar entry.

For large videos in a packaged app, prefer installing them next to the app and using
`VideoSource.File` — the copy costs disk and time on every prepare.

### `VideoSource.Remote` — and what VLC can send

Anything VLC can stream plays: progressive HTTP(S), HLS, and VLC's other network protocols.
The headers map is limited by VLC itself: VLC 3 has per-media options for exactly two request
headers.

| Header | Sent as |
|---|---|
| `User-Agent` | `:http-user-agent` |
| `Referer` | `:http-referrer` |

Header names are matched case-insensitively. **Any other header fails the prepare with
`IllegalArgumentException`** naming the header — deliberately, rather than dropping it: a silently
missing `Authorization` header would surface as a confusing HTTP 401 much later. For protected
streams on desktop, use a signed URL (a token in the query string), or credentials in the URL
(`https://user:password@host/...`) for Basic authentication, which VLC's HTTP module understands.

A header value containing a line break is rejected too, so a value cannot inject another option.

## Readiness and the first frame

`prepare` returns once VLC's parser has opened the source and read its tracks: the state becomes
`Ready` with the duration, and `videoSizeFlow` carries the picture size of the first video track.
**No picture is decoded before the first `play()`** — the surface stays empty (or shows your
placeholder) in `Ready`. A seek made in `Ready` is remembered and applied as playback starts.

## Looping — `RepeatMode.One`

The end of the source is handled by VLCJ's repeat support, which starts the source over when VLC
reports its end. The player never reports `Completed` while looping. The restart re-opens the
input, so there can be a short gap at the loop point — VLC does not offer a gapless loop that can be
switched on and off for a source already loaded.
The playhead reads 0 in the gap, never the end of the cycle that just ended. A seek made in the gap at the loop point is reported at once and applied as soon as the restarted
source has output.

## Volume

`setVolume(1f)` is VLC's 100 % — the source's own level. VLC can amplify to 200 %, but this engine
never does: `1f` means the same on every platform, and amplification clips.

Volume and rate are re-applied each time output starts, because VLC only accepts them once its
audio output exists. A volume set while nothing plays is not lost.

The VLC engine plays rates from 1/32 to 32 (libvlc's range) and uses the nearest bound outside it;
`playbackSpeedFlow` still shows the speed that was asked for.

## Buffering and buffered position

- `isBufferingFlow` follows VLC's cache-fill events: `true` while the cache refills during playback,
  `false` once it is full, paused or stopped.
- `bufferedPositionFlow` is less informative than on Android and iOS, because VLC reports how full
  its cache is, not how far ahead it reaches. The engine reports only what is certain: **the
  duration for a local file or asset** (all of it is there), and **the playhead for a remote
  source** (at least that much has arrived). A seek bar's secondary track therefore adds nothing for
  remote sources on desktop.

## Failures

| Situation | `VideoPlayerState.Error.cause` |
|---|---|
| VLC not installed, wrong CPU architecture, or failed to start | `VlcUnavailableException` |
| File or asset missing | `java.io.FileNotFoundException` |
| Unsupported header, blank URL | `IllegalArgumentException` |
| VLC cannot open or demux the source (404, unreachable host, not a video) | `VlcPlaybackException` |
| VLC reports an error during playback | `VlcPlaybackException` |

VLC's error event carries no detail, so `VlcPlaybackException` cannot tell "404" from "not a video".
To see why, create the player with VLC's verbose log: `createVlcjVideoPlayer(vlcArgs = listOf("-vvv"))`.

A prepare against a host that accepts the connection and never answers waits, like on the other
platforms — until you cancel it (a newer `prepare`, `unload`, `release`, or cancelling the calling
coroutine). Wrap it in `withTimeout` if your screen needs a deadline.

## VLC arguments

`vlcArgs` are passed to the libvlc instance the player creates, for example:

```kotlin
createVlcjVideoPlayer(vlcArgs = listOf("--network-caching=3000", "--no-audio"))
```

An argument libvlc refuses makes every prepare fail with `VlcUnavailableException` (libvlc could not
be initialised). Each player owns one libvlc instance, created on its first prepare and kept for the
player's life — see below.

## Lifecycle and threading

Nothing here differs from the shared contract, but it is worth knowing what happens on desktop:

- **`unload`, a replacing `prepare`, a cancelled `prepare` and `release`** each close the current
  source: its native media player, its last frame, and any temporary asset copy. Every callback from
  VLC's own threads is dropped from the moment the call starts, including callbacks already queued.
  A cancelled `prepare` returns at once even while an asset is still being copied from a slow class loader
  stream; the copy finishes in the background and its temporary file is deleted. Resolutions run on
  views of `Dispatchers.IO` that are not its own limit: 16 threads per engine and 64 per process for all vlcj engines
  together (stuck resolutions of a disposed engine still count until they return). Resolutions stuck on streams that
  never end therefore cannot grow without bound however many engines come and go, and never starve the application's
  own use of `Dispatchers.IO`. Four engines stuck at their share exhaust the process bound; after that the loads of
  every vlcj engine queue until the caller cancels (or the player's load timeout ends them). A queued resolution whose
  load was cancelled never starts and is dropped from the queue at once, with the source and class loader it
  captured. A cancelled `prepare` also returns at once while libvlc is being discovered: that step finishes in the
  background on a resolution thread, takes a place in the same bound, and its result is dropped. A cancelled `prepare` still waits while the libvlc instance is being created (the first `prepare` of an engine, seconds on a cold start): so `prepare` returns, and the load timeout takes effect, only when the creation does. This is one of the two desktop exceptions to "the load timeout bounds `prepare`"; the other is in the [JavaFX engine](../kmptoolkit-video-player-javafx/05-platform-notes.md#known-issue-part-of-a-load-cannot-be-abandoned). Disposing the engine would otherwise block on the creation; a fix is planned as a follow-up.
- **The libvlc instance** — the expensive part, whose creation scans VLC's plugins — is created by
  the first `prepare` and **kept** across all of the above, so switching sources or unloading never
  rebuilds it. `release()` frees it, on the player's background teardown thread after the last
  native media player. A player dropped without `release()` is freed once garbage-collected, as a
  safety net: the native media player of a loaded source, then the instance. The net does not
  cover a player that is **still playing** — it stays reachable and keeps decoding and playing — and
  collection time is up to the JVM, so release every player you create rather than relying on it.
- **Temporary asset copies** (an asset packed in a jar) are deleted when their source is closed. They
  are not registered with the JDK's delete-on-exit list, which would grow with every load; a single
  shutdown hook removes any copy that was never closed. A copy that cannot be deleted when its
  source closes (on Windows, a file the native player still holds open) stays registered, so the
  hook retries it at exit.
- **Nothing slow runs on the calling thread**, which is usually the UI thread. Locating and loading
  libvlc and opening the source run on `Dispatchers.IO`. Stopping and freeing a native player — which
  for a stalled network stream can take as long as libvlc's network timeout — runs on a background
  thread of the player's own, after the call has returned. `unload` and `release` therefore return
  at once; the call only makes the old source unreachable before returning.
