# kmptoolkit-audio-player — Migrating to 7.0.0

What changes for code written against 6.x, in the order you will meet it. Items 1 to 4, 7 and 9 are compile errors or
warnings the compiler shows you; items 5, 6, 8 and 10 are behaviour changes or decisions that no compiler points at. The full
list is under `Breaking` in `CHANGELOG.md`.

If you only consume an `AudioPlayer` (you call `createAudioPlayer(...)`, never implement the interface or an engine),
read items 3, 4, 5 and 6, plus 8 for desktop and 9 for Swift. Items 1, 2 and 7 are for implementers.

## 1. Hand-written `AudioPlayer`s

`AudioPlayer` gains nine abstract members and is now `@SubclassOptInRequired(ToolkitInheritanceApi::class)`, so every
implementation fails to compile with a missing-member or opt-in error. Find them with:

```bash
rg -n "(object|class)\b.*:\s*AudioPlayer\s*(\{|$)" -g '*.kt'
```

The pattern misses an implementation whose supertype list spans lines; the compiler lists any it missed.

**(a) Test doubles become a real player over the fake engine.** This is the recommended form: your test then runs the
state machine that ships.

```kotlin
// Before
class FakeAudioPlayer : AudioPlayer { /* every member by hand */ }

// After
val engine = FakePlaybackEngine()
val player: AudioPlayer = createAudioPlayer(engine, coroutineContext = testDispatcher)
```

`FakePlaybackEngine.loadedSources` still records every load, and `completePlayback()`, `failPlayback(cause)` and
`setBuffering(...)` drive the player from the outside. See [`06-testing.md`](06-testing.md).

**(b) Doubles that must set a state synchronously** (a `@Preview` stub, or a test whose body writes the state
directly) opt in, delete their `override val playbackSpeed`, and paste the nine members:

```kotlin
// Before
class PreviewAudioPlayer : AudioPlayer {
    override val playbackSpeed: Float = 1f
    // …
}

// After
@OptIn(ToolkitInheritanceApi::class)          // io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
class PreviewAudioPlayer : AudioPlayer {
    // `playbackSpeed` deleted: it now has a deprecated default body.
    override val playbackSpeedFlow: StateFlow<Float> = MutableStateFlow(1f)
    override val playbackSpeedRange: ClosedFloatingPointRange<Float> = 0.25f..3f
    override val volumeFlow: StateFlow<Float> = MutableStateFlow(1f)
    override val isMutedFlow: StateFlow<Boolean> = MutableStateFlow(false)
    override val repeatModeFlow: StateFlow<RepeatMode> = MutableStateFlow(RepeatMode.Off)
    override val isBufferingFlow: StateFlow<Boolean> = MutableStateFlow(false)

    override fun setVolume(volume: Float) = Unit
    override fun setMuted(muted: Boolean) = Unit
    override fun setRepeatMode(mode: RepeatMode) = Unit
    // …the members you already had
}
```

`@ToolkitInheritanceApi` comes from `kmptoolkit-core`, which `kmptoolkit-audio-player` exposes as an `api`
dependency, so the import resolves with no build change. A decorator must also delegate `unload()`: the interface
default only calls `stop()`.

## 2. Custom `PlaybackEngine`s

Find them with:

```bash
rg -n ":\s*PlaybackEngine\b" -g '*.kt'
```

Each fails to compile until it has the new members. Add:

- `setVolume(volume: Float)` and `setLooping(looping: Boolean)` with real behaviour. Both apply to the loaded source and
  to every later one until changed. While looping the engine restarts at the end and never reports `onCompleted`.
- Buffering: call `listener?.onBufferingChanged(true)` when playback starts waiting for data and `false` when it
  resumes.
- `dispose()` if the engine holds something across sources (a thread, a pool, a native instance). The player calls it
  exactly once, last, from `release()`. The default does nothing.
- `supportedSpeedRange` if the backend cannot do every rate (default: any). It is read once and must be constant; an
  empty range, a `NaN` or negative bound, an infinite lower bound or `0f..0f` makes `createAudioPlayer` throw
  `IllegalArgumentException`.

Then read the new contract in [`04-api-reference.md`](04-api-reference.md#the-engine-contract): any thread but never
two calls at once, the listener may be called from any thread and while the engine holds a lock, `seekTo` receives at most
`Long.MAX_VALUE / 1_000_000`, a cancelled `load` returns promptly, and a method that throws no longer wedges the player.
A Media3 engine, for example:

```kotlin
class ExoPlaybackEngine(context: Context) : PlaybackEngine {
    private var listener: PlaybackEngineListener? = null
    // …load, start, pause, seekTo, setSpeed, durationMs, positionMs, release as before

    override fun setVolume(volume: Float) { player.volume = volume }
    override fun setLooping(looping: Boolean) {
        player.repeatMode = if (looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    // In Player.Listener.onPlaybackStateChanged:
    //   listener?.onBufferingChanged(state == Player.STATE_BUFFERING)

    override val supportedSpeedRange: ClosedFloatingPointRange<Float> = 0.1f..4f
    override fun dispose() { /* free anything that outlives a source */ }
}
```

## 3. `playbackSpeed` reads on an `AudioPlayer`

`playbackSpeed` is deprecated; the warning names each use exactly. Replace it with `playbackSpeedFlow.value`, or collect
the flow:

```kotlin
// Before
val speed: Float = player.playbackSpeed

// After
val speed: Float = player.playbackSpeedFlow.value
```

`rg -n "\.playbackSpeed\b"` also finds unrelated properties of the same name; change only those whose receiver is an
`AudioPlayer`. If your app mirrors the speed in its own state only because `playbackSpeed` could not be observed,
that mirror can now be replaced by collecting `playbackSpeedFlow`. Use `playbackSpeedRange` to build a speed menu that
offers only accepted rates.

## 4. `copy` and destructuring of sources or config

`AudioSource.Asset`, `File`, `Remote` and `AudioPlayerConfig` are plain classes: `copy` and `componentN` are gone,
equality is kept. Find the candidates with:

```bash
rg -n "AudioSource\.(Asset|File|Remote)\(|AudioPlayerConfig\(" -g '*.kt'
```

and inspect each for `.copy(` and `val (`:

```kotlin
// Before
val slower: AudioPlayerConfig = config.copy(maxPlaybackSpeed = 2f)

// After
val slower = AudioPlayerConfig(
    positionUpdateIntervalMs = config.positionUpdateIntervalMs,
    minPlaybackSpeed = config.minPlaybackSpeed,
    maxPlaybackSpeed = 2f,
    loadTimeout = config.loadTimeout,
)
```

## 5. The load deadline

`prepare` now ends in `Error(AudioPlayerLoadTimeoutException)` when a source has not settled within
`AudioPlayerConfig.loadTimeout` (30 s by default) **on every platform**. On Android and iOS it used to wait without
bound.

- Remove a `withTimeout` or `withTimeoutOrNull` wrapper that only added a deadline, or keep it when it is shorter than
  the new one.
- Pass `AudioPlayerConfig(loadTimeout = Duration.INFINITE)` to keep unbounded loads. Do not do that with the JavaFX
  engine: on macOS it can stay silent about a file it cannot decode.
- Handle the new cause in error UIs: `is AudioPlayerLoadTimeoutException`.
- A unit test that loads through a real platform engine under `runTest` needs `loadTimeout = Duration.INFINITE`, because
  the deadline runs on virtual time there.
- A test whose `FakePlaybackEngine` load is deliberately long or never finishes (`loadDelayMs` of 30 s or more, or a
  huge value followed by `advanceUntilIdle()` or `advanceTimeBy(...)` past 30 s) now ends in
  `Error(AudioPlayerLoadTimeoutException)` after 30 s of virtual time, and no compiler points at it. Pass
  `AudioPlayerConfig(loadTimeout = Duration.INFINITE)` when the deadline is not what the test is about.

```kotlin
// Before
val loaded: Unit? = withTimeoutOrNull(30.seconds) { player.prepare(source) }

// After
player.prepare(source)
(player.stateFlow.value as? PlayerState.Error)?.takeIf { it.cause is AudioPlayerLoadTimeoutException }?.let { showRetry() }
```

## 6. Behaviour changes with no code change

- **A completion before a seek away from the end is dropped.** A player that was `Playing` and is sought away from
  the end while the end was being reported keeps playing from the seek target instead of ending `Completed`. An app
  that relied on `Completed` there no longer gets it.
- **A `prepare` after an earlier one frees the engine's source first.** Whether that source is loaded, completed or
  failed, the player calls `PlaybackEngine.release()` before it loads the next, unless an `unload`, a cancellation or a
  timeout already freed it. Counts of `FakePlaybackEngine.releaseCount`: `prepare; release()` = 1,
  `prepare; unload()` = 1, `prepare; prepare; release()` = 2 (it was 1), `prepare; unload(); release()` = 2. Change the
  expected count of a test that asserts the old one.
- **`release()` and `unload()` rethrow what the engine throws**, after the player has settled on `Idle` and been
  disposed (when the teardown waits for an abandoned load to unwind, it finishes after `release()` has returned and what the engine throws then is dropped). Before, an engine exception could leave the player half released.
- **`FakePlaybackEngine.completePlayback()` while looping rewinds without reporting.** A test that loops (`setRepeatMode(RepeatMode.One)`) and waits for
  `Completed` no longer sees it, which is what a looping platform does.
- **Stalls are `isBufferingFlow`, not `Preparing`.** A player waiting for data mid-playback stays `Playing`.

## 7. The `ToolkitInheritanceApi` import (video implementers)

`ToolkitInheritanceApi` moved to `kmptoolkit-core`. If you implement `VideoPlayer` or `VideoControlsScope`, change one
import; nothing else changes (no build change: `kmptoolkit-video-player` exposes core as an `api` dependency):

```bash
rg -n "video\.player\.ToolkitInheritanceApi" -g '*.kt'
```

```kotlin
// Before
import io.github.jamal_wia.kmptoolkit.video.player.ToolkitInheritanceApi
// After
import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
```

## 8. Desktop

To play audio on desktop, add the `jvm()` target to the shared module, one engine artifact to the desktop source set,
and a factory in a `jvmMain` file:

```kotlin
// AudioModule.jvm.kt
import io.github.jamal_wia.kmptoolkit.audio.player.javafx.createJavaFxAudioPlayer

fun createPlatformAudioPlayer(): AudioPlayer =
    createJavaFxAudioPlayer(assetDirectories = listOf("sounds"))
```

JavaFX needs the OpenJFX jars per OS and JDK 25; vlcj needs an installed VLC of the JVM's architecture and runs on
JDK 21. See [`02-getting-started.md`](02-getting-started.md#desktop) and [`05-platform-notes.md`](05-platform-notes.md#desktop).
Both engines are GPL-licensed: read the licence lines before you ship.

## 9. Swift

`AudioPlayerConfig(…)` takes the new `loadTimeout` argument: Kotlin default arguments are not exported to Swift, so
every Swift call of the initializer must pass it. `loadTimeout` is a `kotlin.time.Duration`, a value class that Kotlin/Native
exports as its underlying primitive: pass the exported `DEFAULT_LOAD_TIMEOUT` constant (take the exact spelling from your
generated framework header) rather than writing a raw value. A Java caller can use only the no-argument constructor. The new flows (`volumeFlow`, `isMutedFlow`, `repeatModeFlow`,
`isBufferingFlow`, `playbackSpeedFlow`) are visible as `StateFlow`s.

## 10. Checking the result

Build every target your shared module has. The compiler finds items 1 to 4 and 7. Search for tests that assert a release
count or wait for `Completed` under a loop (item 6), for tests with a long `loadDelayMs` (item 5), and for
`withTimeout` around `prepare` (item 5).
