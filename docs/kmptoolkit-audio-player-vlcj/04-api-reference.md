# kmptoolkit-audio-player-vlcj — API reference

Package `io.github.jamal_wia.kmptoolkit.audio.player.vlcj`. Everything here is *Since 7.0.0.*

## `createVlcjAudioPlayer`

```kotlin
public fun createVlcjAudioPlayer(
    config: AudioPlayerConfig = AudioPlayerConfig(),
    coroutineContext: CoroutineContext = Dispatchers.Default,
    vlcArgs: List<String> = emptyList(),
    classLoader: ClassLoader? = null,
    assetDirectories: List<String> = emptyList(),
): AudioPlayer
```

Creates a player in `PlayerState.Idle`. Touches no libVLC code.

| Parameter | Meaning |
|---|---|
| `config` | the common tunables; the speed range is intersected with `1/32..32` |
| `coroutineContext` | hosts the position polling only; never `Dispatchers.Main` by default |
| `vlcArgs` | extra libVLC arguments, copied at creation; one libVLC refuses fails the first `prepare` with `Unavailable` |
| `classLoader` | resolves `AudioSource.Asset`; `null` = the calling thread's context class loader, else this library's |
| `assetDirectories` | classpath prefixes tried in order after the path itself; copied at creation |

## `isVlcAudioPlayerAvailable`

```kotlin
public fun isVlcAudioPlayerAvailable(): Boolean
```

Whether a libVLC matching this JVM's CPU architecture can be found and loaded. Never throws for a failure of the runtime: any, an `Error` included, answers `false`; only an `OutOfMemoryError` or a `StackOverflowError` propagates. Remembers a success.
Blocks its caller while it searches for and loads libVLC: call it off the UI thread.

## `VlcAudioPlayerException`

```kotlin
public sealed class VlcAudioPlayerException : IllegalStateException {
    public class Unavailable : VlcAudioPlayerException
    public class Playback : VlcAudioPlayerException
}
```

- `Unavailable`: libVLC was not found, does not match the JVM's CPU architecture, or could not be initialised;
  `cause` is what libVLC or its binding reported, when there was one.
- `Playback`: VLC could not open or play the source. VLC's error event carries no detail; its own log (`-vvv`) does.

Diagnostics for developers, not text for users. The sealed class may gain cases in a minor release, so a `when` over it
needs an `else` branch.

## Not public

The adapter and the video engine are `implementation` dependencies: no `…video…` type and no VLCJ type appears in this
artifact's public signatures or in the `api/` dump (a test checks it).
