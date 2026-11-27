# kmptoolkit-audio-player-javafx — Guide

## Choosing an engine at runtime

```kotlin
// Off the UI thread: the first call can take up to about 10 s while the toolkit starts.
val player: AudioPlayer =
    if (withContext(Dispatchers.IO) { isJavaFxAudioPlayerAvailable() }) createJavaFxAudioPlayer()
    else createVlcjAudioPlayer() // kmptoolkit-audio-player-vlcj, when the app ships it
```

`true` does not promise that every source decodes; a source JavaFX cannot decode still fails in `prepare` with a
`javafx.scene.media.MediaException`.

## Assets

`AudioSource.Asset(path)` is a classpath resource. A leading `/` is stripped. A path that is empty or blank after that (`""`, `"/"`, `"  "`) ends in
`Error(IllegalArgumentException)`. When the path is not found as given, the
directories of `assetDirectories` are tried in order (`"$dir/$path"`, trailing `/` trimmed); when none matches, the
path itself is handed on and the engine reports `FileNotFoundException`. A resource inside a jar plays through a
`jar:` URL.

```kotlin
val player = createJavaFxAudioPlayer(assetDirectories = listOf("sounds", "audio/ui"))
player.prepare(AudioSource.Asset("chime.mp3")) // sounds/chime.mp3, then audio/ui/chime.mp3
```

`classLoader` selects the loader that resolves them; `null` is the calling thread's context class loader, else this
library's. The list is copied when the player is created.

Each name is asked of the class loader once per load, in a lookup that a cancelled `prepare` or `loadTimeout` abandons:
a class loader that stalls does not hold the player. The JavaFX engine behind the player is given that answer instead
of asking again.

## The load deadline

Every `prepare` is bounded by `AudioPlayerConfig.loadTimeout` (30 s by default), on every platform. This engine has
no ready timer of its own, so the common one is the only deadline. Sources JavaFX neither opens nor rejects (on macOS
a file it starts to parse but cannot decode, or an `https` source whose TLS handshake fails) therefore end as
`AudioPlayerLoadTimeoutException` after `loadTimeout`. **Never pass `Duration.INFINITE` with this engine**: such a
source would then wait forever.

Not covered by the deadline: see "Known issue: part of a load cannot be abandoned" in
[`05-platform-notes.md`](05-platform-notes.md).

## Volume, mute, repeat, speed

All of them are the common `AudioPlayer` API. Volume is `MediaPlayer.volume` (0..1), mute folds to volume 0,
`RepeatMode.One` uses JavaFX's `cycleCount = INDEFINITE` (no `Completed` while it is on). The speed range is the
config's intersected with JavaFX's `0..8`: `createJavaFxAudioPlayer(AudioPlayerConfig(maxPlaybackSpeed = 64f))`
reports a `playbackSpeedRange` ending at `8f`.

## Errors

`PlayerState.Error.cause` is `JavaFxAudioPlayerException.RuntimeUnavailable` for a missing runtime, a toolkit that
cannot start or has exited; `AudioPlayerLoadTimeoutException` for a deadline; `AudioPlayerReleasedException` for a call
after release; otherwise what the platform reported (`FileNotFoundException`, `MediaException`,
`IllegalArgumentException`).
