# kmptoolkit-audio-player-vlcj — Guide

## Choosing an engine at runtime

```kotlin
// Off the UI thread: the probe searches for libvlc and loads it.
val player: AudioPlayer =
    if (withContext(Dispatchers.IO) { isVlcAudioPlayerAvailable() }) createVlcjAudioPlayer()
    else createJavaFxAudioPlayer() // kmptoolkit-audio-player-javafx, when the app ships it
```

`true` does not promise that every source plays; a source VLC cannot open still fails in `prepare` with
`VlcAudioPlayerException.Playback`.

## Assets

`AudioSource.Asset(path)` is a classpath resource. A leading `/` is stripped. A path that is empty or blank after that (`""`, `"/"`, `"  "`) ends in
`Error(IllegalArgumentException)`. When the path is not found as given, the
directories of `assetDirectories` are tried in order (`"$dir/$path"`, trailing `/` trimmed); when none matches, the
path itself is handed on and the engine reports `FileNotFoundException`. A resource inside a jar is copied to a
temporary file for VLC.

```kotlin
val player = createVlcjAudioPlayer(assetDirectories = listOf("sounds", "audio/ui"))
player.prepare(AudioSource.Asset("chime.mp3")) // sounds/chime.mp3, then audio/ui/chime.mp3
```

`classLoader` selects the loader that resolves them; `null` is the calling thread's context class loader, else this
library's. The list is copied when the player is created.

## libVLC arguments

`vlcArgs` are handed to libVLC as `createVlcjVideoPlayer` hands them (copied at creation):
`createVlcjAudioPlayer(vlcArgs = listOf("-vvv"))` turns on VLC's own log, which is the only place that says why a source
failed. An argument libVLC refuses makes the first `prepare` fail with `VlcAudioPlayerException.Unavailable`.

## The load deadline

Every `prepare` is bounded by `AudioPlayerConfig.loadTimeout` (30 s by default), on every platform, with one limit
here: the creation of the libvlc instance (the first `prepare` of an engine) is not cut short (see "Known limits" in
[`05-platform-notes.md`](05-platform-notes.md)). The VLCJ engine
has no timer of its own while it opens a source, so the common one is the only deadline: a source VLC neither opens nor
rejects (for example a server that accepts a connection and never answers) ends as `AudioPlayerLoadTimeoutException`
after `loadTimeout`. Do not pass `Duration.INFINITE` for sources of that kind.

## Volume, mute, repeat, speed

All of them are the common `AudioPlayer` API. Volume is VLC's 0..100 (the engine never amplifies above 100), mute
folds to volume 0, `RepeatMode.One` uses VLC's repeat (a short gap at the wrap is possible). The speed range is the
config's intersected with libVLC's `1/32..32`: `createVlcjAudioPlayer(AudioPlayerConfig(maxPlaybackSpeed = 64f))`
reports a `playbackSpeedRange` ending at `32f`. Speed keeps the pitch (VLC's scaletempo).

## Errors

`PlayerState.Error.cause` is `VlcAudioPlayerException.Unavailable` for a libVLC that is missing, of another CPU
architecture, or that refuses its arguments; `VlcAudioPlayerException.Playback` for a source VLC cannot open or an
error while playing; `AudioPlayerLoadTimeoutException` for a deadline; `AudioPlayerReleasedException` for a call after
release; otherwise what the platform reported (`FileNotFoundException`, `IllegalArgumentException`). No video type is
anywhere in the cause chain: a cause that is one is replaced by a plain `IllegalStateException` that keeps its message
and stack trace. The `cause` of `Unavailable` can be a VLCJ, JNA or libVLC type (for example an
`UnsatisfiedLinkError`), kept for diagnostics.
