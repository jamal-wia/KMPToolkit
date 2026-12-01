# kmptoolkit-audio-player-javafx — API reference

Package `io.github.jamal_wia.kmptoolkit.audio.player.javafx`. Everything here is `@since 7.0.0`.

## `createJavaFxAudioPlayer`

```kotlin
public fun createJavaFxAudioPlayer(
    config: AudioPlayerConfig = AudioPlayerConfig(),
    coroutineContext: CoroutineContext = Dispatchers.Default,
    classLoader: ClassLoader? = null,
    assetDirectories: List<String> = emptyList(),
): AudioPlayer
```

Creates a player in `PlayerState.Idle`. Touches no JavaFX class.

| Parameter | Meaning |
|---|---|
| `config` | the common tunables; the speed range is intersected with `0..8` |
| `coroutineContext` | hosts the position polling only; never `Dispatchers.Main` by default |
| `classLoader` | resolves `AudioSource.Asset`; `null` = the calling thread's context class loader, else this library's |
| `assetDirectories` | classpath prefixes tried in order after the path itself; copied at creation |

## `isJavaFxAudioPlayerAvailable`

```kotlin
public fun isJavaFxAudioPlayerAvailable(): Boolean
```

Whether the OpenJFX media classes are on the classpath and the toolkit is running or can be started. Never throws for a failure of the
runtime: any, an `Error` included, answers `false`; only an `OutOfMemoryError` or a `StackOverflowError` propagates; remembers a permanent failure (an `Error` the runtime does not recognise is answered `false` but not remembered). Blocks its caller, up to about 10 s while it starts the toolkit the first time: call it
off the UI thread.

## `JavaFxAudioPlayerException`

```kotlin
public sealed class JavaFxAudioPlayerException : Exception {
    public class RuntimeUnavailable : JavaFxAudioPlayerException
}
```

`RuntimeUnavailable`: OpenJFX is missing, the toolkit cannot start (no display), or it has exited; `cause` is what
JavaFX reported. A diagnostic for developers, not text for users. The sealed class may gain cases in a minor release.

## Not public

The adapter and the video engine are `implementation` dependencies: no `…video…` type appears in this artifact's
public signatures or in the `api/` dump (a test checks it).
