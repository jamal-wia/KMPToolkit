# kmptoolkit-audio-player — API reference

Package `io.github.jamal_wia.kmptoolkit.audio.player`. Every symbol below is public API and covered
by the module's ABI dump; anything not listed here is `internal` and may change in any release.
Symbols added in 7.0.0 carry *Since 7.0.0.*

All positions and durations are **milliseconds**.

---

## `AudioPlayer`

```kotlin
@SubclassOptInRequired(ToolkitInheritanceApi::class)
public interface AudioPlayer : AutoCloseable
```

The headless player. Obtain one from a platform factory; do not implement it yourself — implement
[`PlaybackEngine`](#playbackengine) instead, so the state machine stays shared. Only KMPToolkit implements this
interface, so a new abstract member may arrive in any release; an implementation outside the library has to opt in to
[`@ToolkitInheritanceApi`](#toolkitinheritanceapi). For a test double, use
`createAudioPlayer(FakePlaybackEngine())` (see [`06-testing.md`](06-testing.md)). *Opt-in since 7.0.0.*

### Properties

| Member | Contract |
|---|---|
| `val stateFlow: StateFlow<PlayerState>` | Current state. Starts at `Idle`, never completes. Safe to collect from any thread. |
| `val playbackPositionFlow: StateFlow<Long>` | Playhead in ms, refreshed every `positionUpdateIntervalMs` while `Playing`. The other states keep the playhead as it is: `Paused` the position it paused at, `Ready` the position of the last `seekTo`, `Completed` the duration. It is `0` in `Idle` and after `prepare`, `stop()`, `unload()` and `release()`. |
| `val playbackSpeedFlow: StateFlow<Float>` | Rate in effect, always inside `playbackSpeedRange`. `1.0` (clamped into the range) until `setPlaybackSpeed`. Survives `prepare` and `unload`. *Since 7.0.0.* |
| `val playbackSpeedRange: ClosedFloatingPointRange<Float>` | The rates `setPlaybackSpeed` accepts: the configured `minPlaybackSpeed..maxPlaybackSpeed` intersected with the engine's `supportedSpeedRange`. Constant per player. If the two ranges do not overlap it collapses to the single engine bound nearest the configured range. *Since 7.0.0.* |
| `val volumeFlow: StateFlow<Float>` | Output volume, `0f..1f`, independent of mute. `1f` until `setVolume`. Survives `prepare` and `unload`. *Since 7.0.0.* |
| `val isMutedFlow: StateFlow<Boolean>` | Whether output is muted. Muting keeps `volumeFlow`. `false` until `setMuted`. Survives `prepare` and `unload`. *Since 7.0.0.* |
| `val repeatModeFlow: StateFlow<RepeatMode>` | What happens at the end of the source. `RepeatMode.Off` until `setRepeatMode`. Survives `prepare` and `unload`. *Since 7.0.0.* |
| `val isBufferingFlow: StateFlow<Boolean>` | Whether playback is stalled waiting for data. Independent of `stateFlow`. `false` while nothing is loaded; reset to `false` on `Completed`, `Error`, `unload`, `release` and every new `prepare`; a stall reported while the source is still loading is published when the load settles. *Since 7.0.0.* |
| `val playbackSpeed: Float` | **Deprecated (WARNING)**: observe `playbackSpeedFlow`. Default body is `playbackSpeedFlow.value`. |

### `suspend fun prepare(source: AudioSource)`

Loads `source`, suspending until it is playable or has failed. Discards any previously loaded
source, resets the playhead to `0`, and applies the speed, volume, mute and repeat mode before `Ready`.

- Passes through `Preparing`, settles on `Ready(duration)` or `Error(cause)`.
- **Does not throw on failure** — the platform `Throwable` arrives as `PlayerState.Error`.
- **Honors cancellation** — the partially loaded engine is released, the state returns to `Idle` (playhead `0`,
  polling stopped, also when the caller was cancelled before the call began), and `CancellationException` propagates.
- **A newer `prepare` replaces this one** — the older load is cancelled and fully unwound before the
  newer one starts; the replaced call returns normally without writing any state.
- **An engine's own `CancellationException` is a failure** — one thrown by the engine while the
  caller is still active (an engine's own timeout) is a load failure and arrives as `Error`; only the
  caller's own cancellation, or a newer `prepare`/`unload`/`release`, ends the call by cancellation.
- **A blank `AudioSource.File` path is refused** — it ends in `Error(IllegalArgumentException)` and the
  engine is never asked to load it. The engine's `release()` still runs; if it throws, that failure
  is attached as suppressed and the `IllegalArgumentException` stays the error.
- **A load is bounded by `AudioPlayerConfig.loadTimeout`** (30 s by default, on every platform and engine; a few desktop load steps
  cannot be cut short, see the [platform notes](05-platform-notes.md#the-load-deadline-everywhere)). A source
  that has not settled by then is abandoned: the engine's load is cancelled, nothing stays loaded, the state becomes
  `Error(AudioPlayerLoadTimeoutException)` and the call returns normally. `Duration.INFINITE` disables the bound.
  A caller that wants a shorter deadline for one call can still wrap it in `withTimeoutOrNull`; cancellation returns
  to `Idle`. *Since 7.0.0.*
- **A `prepare` after an earlier one frees the engine's source first** (loaded, completed or failed; unless an `unload`,
  a cancellation or a timeout already freed it) through `PlaybackEngine.release()`, and what the replaced
  source's engine reports afterwards is dropped. If that release throws, the state settles on `Error(cause)` and
  `prepare` returns. *Since 7.0.0.*
- After `release()`: sets `Error(AudioPlayerReleasedException)` and loads nothing; every later call reports the same `Error` instance, so a consumer that retries on `Error` does not loop. After `unload()`
  it works as on a fresh player.

### Transport

Every transport call below is **ignored** unless the current state satisfies `isPlayable`, and ignored entirely after
`release()`. Settings belong to the player: the settings calls (`setPlaybackSpeed`, `setVolume`, `setMuted`,
`setRepeatMode`) take effect in their flow at once in any state, including before the first `prepare`; after `release()`
they still record their (clamped) value in their flow but never reach the engine.

| Member | Contract |
|---|---|
| `fun play()` | `Ready`/`Paused`/`Completed` → `Playing`, starts position polling. Ignored while already `Playing`. From `Completed`, or with the playhead sitting on the end (a seek onto the end of a completed source), it starts over from `0`, like `replay()`. |
| `fun pause()` | `Playing` → `Paused(duration, currentPosition)`, stops polling. Ignored in any other state. |
| `fun stop()` | Any playable → `Ready(duration)` with the playhead at `0`; the source stays loaded. |
| `fun seekTo(positionMs: Long)` | Moves the playhead, clamped to `0..duration`. `Playing` stays `Playing`, `Paused` stays `Paused`, `Completed` becomes `Paused`. |
| `fun seekForward(amountMs: Long = DEFAULT_SEEK_AMOUNT_MS)` | `seekTo(position + amountMs)`; the addition saturates, so `Long.MAX_VALUE` lands on the end. While the duration is not known yet (`0`) there is no end to clamp to, so `seekForward`/`seekBackward` pass the target on (never below `0`) instead of rewinding to the start. |
| `fun seekBackward(amountMs: Long = DEFAULT_SEEK_AMOUNT_MS)` | `seekTo(position - amountMs)`. |
| `fun replay()` | Seek to `0` and play. Valid from any playable state, including `Completed`. |
| `fun setPlaybackSpeed(speed: Float)` | Clamps into `playbackSpeedRange` and stores it. Pushed to the platform immediately while playing, on the next `play()` otherwise. Never rejects a value: infinities clamp to the range ends, `NaN` is ignored (the current rate stays). Records the clamped rate even after release. |
| `fun setVolume(volume: Float)` | Clamps into `0f..1f` (`NaN` ignored, `-0f` becomes `0f`) and stores it; does not change `isMutedFlow`. While a source is loaded the engine receives the new volume at once (`0f` if muted); otherwise it is applied to the next source. Recorded even after release; never reaches the engine then. *Since 7.0.0.* |
| `fun setMuted(muted: Boolean)` | Mutes or unmutes; `volumeFlow` is kept, so unmuting restores it. Recorded even after release; never reaches the engine then. *Since 7.0.0.* |
| `fun setRepeatMode(mode: RepeatMode)` | Sets what happens at the end; takes effect for the loaded source and later ones. Under `RepeatMode.One` the state never becomes `Completed`. Recorded even after release; never reaches the engine then. *Since 7.0.0.* |

### Lifecycle

| Member | Contract |
|---|---|
| `fun unload()` | Abandons a load in flight, takes the loaded source's native handle out of service (its teardown never blocks the caller), stops polling, resets to `Idle`/`0` with `isBufferingFlow` `false`. Keeps the speed, volume, mute, repeat mode and the engine listener; the next `prepare` works. No effect after `release()`. If the engine throws while freeing, the player still ends `Idle` and the exception is rethrown. The interface default only calls `stop()` (for implementations that opt in) — a decorator must delegate it. *Since 1.5.0.* |
| `fun release()` | Takes the native handle out of service (at once, or as soon as a blocking load still running on the platform has unwound; the platform's teardown of it never blocks the caller), cancels polling, detaches the engine listener, disposes the engine, resets to `Idle`/`0`. **Idempotent.** Not reversible. If the engine throws, the player still ends `Idle` and disposed, and the exception is rethrown (when the teardown waits for an abandoned load to unwind, it finishes after `release()` has returned and what the engine throws then is dropped). |
| `override fun close()` | Alias for `release()`, so a player works with `use { }`. |

**Threading.** Drive one player from one thread. Every transition is serialized inside the player —
transport and settings calls, the position poll and the platform's events (end, failure, stall) — so none overwrites a
state another just wrote. Every flow is safe to collect anywhere. `release()` cannot double-free, but
a transport call racing a release may be applied or dropped.

**A collector that calls back.** A collector of `stateFlow`, or of any other flow of the player, on an immediate
dispatcher (`Dispatchers.Main.immediate`, `Unconfined`) may call the player from inside the update. Such a call acts on
the state the running transition is establishing (inside the writes of `pause()` it treats the player as `Paused`, inside
those of a failure as `Error`), even though `stateFlow`, written last, still holds the state being left until that final
write; and the transition stops writing as soon as the call has changed the player and calls nothing more on the engine,
so the call is never undone. The exceptions are the calls whose result is the point of the call: `unload()`, `release()`
and a `prepare` whose caller was cancelled still end in `Idle` (unless a `prepare` called from inside them now owns the
source), and a `prepare` that has not been replaced resets the source flows and loads. `setRepeatMode` pushes the
mode the flow holds afterwards, not its parameter, to the engine.

**An engine that calls back.** An engine may call the player from inside one of its own methods (an app callback it
forwards synchronously, a `play()` for instance, or an error handler that releases the player). Such a call takes effect
right after the player call that was driving the engine, before that call returns, the same way the engine's own event
reports do. Until then the call has done nothing: it returns to the engine at once, the state and the flows are
unchanged, and anything it throws is dropped. It then acts on what the driving call published, so it cannot be undone and
cannot leave the player half-way between two states (a `pause()` made from inside the engine's `start()` leaves the
player `Paused` once `play()` returns). After `release()` the engine is never called again: `dispose` is the last call
it receives. `prepare`, a `suspend` function, is not delayed this way: one an engine starts synchronously in a coroutine
from inside one of its methods runs at once, and the interrupted transition stops there.

**An engine call that throws halfway.** A transport call whose first engine call succeeded and whose next one throws
(`stop()` pausing and then refusing the seek, `play()` starting and then refusing the rate, `replay()`) settles the
player on `Error(cause)` and stops the poll, and the caller still gets the exception, so the state never says `Playing`
over a paused engine or `Ready` over a started one. The engine is not paused again: after such an `Error` it may be
running, as after a failed poll.

---

## `PlayerState`

```kotlin
public sealed interface PlayerState
```

| Case | Data | Meaning |
|---|---|---|
| `Idle` | — | Nothing loaded. Initial state, and the state after `release()`. |
| `Preparing` | — | Loading. No duration yet. A stall during playback is not this state: see `isBufferingFlow`. |
| `Ready` | `duration` | Loaded, never started (or stopped back to the start). A length known earlier is kept by `stop()`. |
| `Playing` | `duration`, `currentPosition` | Advancing; position refreshed each poll, and a length the platform reports late replaces a `0` duration (once a length is known for the loaded source, no state reverts it to `0`). |
| `Paused` | `duration`, `currentPosition` | Suspended at `currentPosition`. A length known earlier is kept, also by a seek out of `Completed`. |
| `Completed` | `duration` | Played to the end; the source stays loaded. A length known earlier is kept; a source of unknown length completes with the position where it ended as its length (`playbackPositionFlow` stays there). |
| `Error` | `cause: Throwable` | Load or playback failed. **No display string** — the cause is the platform's own exception. |

A `duration` of `0` means the platform has not reported one, not an error. A length the platform reports later replaces it at the next position update, pause or seek (a `Ready` player picks it up at a seek); once a length is known for the loaded source, no state reverts it to `0`. A source of unknown length that plays to its end completes as `Completed(duration = where it ended)`, and that length then counts as known (`replay` and `stop` keep it).

### Extension properties

| Symbol | Returns |
|---|---|
| `val PlayerState.isPlayable: Boolean` | `true` for `Ready`, `Playing`, `Paused`, `Completed`. The predicate the transport calls use. |
| `val PlayerState.isPlaying: Boolean` | `true` only for `Playing`. |
| `val PlayerState.duration: Long?` | Duration, or `null` where no source is loaded. |
| `val PlayerState.playbackPosition: Long?` | Position for `Playing`/`Paused`, `duration` for `Completed`, `null` otherwise — including `Ready`, where "loaded, never started" is deliberately not reported as position `0`. |
| `val PlayerState.progress: Float` | `playbackPosition / duration`, clamped to `0f..1f`. `0f` whenever either is missing or the duration is non-positive, so it is never `NaN`. |

---

## `AudioSource`

```kotlin
public sealed interface AudioSource
```

`Asset`, `File` and `Remote` are plain classes with value equality (`equals`, `hashCode`, `toString`), not data
classes: `copy` and `componentN` are gone so a source can gain an optional property without a binary break.
*Since 7.0.0.*

| Case | Data | Resolution |
|---|---|---|
| `Asset(path)` | path relative to the bundled-resource root, **with extension** | Android `assets/`; iOS bundle lookup; JVM classpath resource, then the factory's `assetDirectories` — see [`05-platform-notes.md`](05-platform-notes.md) |
| `File(path)` | absolute file path, not blank | Read directly. The library never creates, downloads, or deletes it. |
| `Remote(url)` | absolute URL | Streamed. Cleartext `http://` is blocked by default on Android and iOS, allowed on desktop. |

---

## `AudioPlayerConfig`

```kotlin
public class AudioPlayerConfig(
    public val positionUpdateIntervalMs: Long = 100L,
    public val minPlaybackSpeed: Float = 0.25f,
    public val maxPlaybackSpeed: Float = 3.0f,
    public val loadTimeout: Duration = 30.seconds,
)
```

A plain class with value equality, not a data class (`copy` and `componentN` are gone). `loadTimeout` is the last
parameter, so existing positional calls keep compiling; **Swift** callers of the initializer pass it explicitly,
because Kotlin default arguments are not exported to Swift. *Class and `loadTimeout` since 7.0.0.*

Validated in `init`; each rule throws `IllegalArgumentException`:

- `positionUpdateIntervalMs > 0`
- `minPlaybackSpeed` finite and `> 0`
- `maxPlaybackSpeed` finite and `>= minPlaybackSpeed`
- `loadTimeout` positive; `Duration.INFINITE` is allowed and disables the load deadline (no timer is started)

The defaults are exposed as `AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS`,
`DEFAULT_MIN_PLAYBACK_SPEED`, `DEFAULT_MAX_PLAYBACK_SPEED` and `DEFAULT_LOAD_TIMEOUT` (`30.seconds`, since 7.0.0).

---

## `AudioPlayerReleasedException`

```kotlin
public class AudioPlayerReleasedException : IllegalStateException
```

Carried by `PlayerState.Error` when `prepare` is called after `release`. Never thrown — it exists so
"the player is dead" is a type check rather than a string match.

---

## `AudioPlayerLoadTimeoutException`

```kotlin
public class AudioPlayerLoadTimeoutException(public val timeout: Duration) : Exception
```

Carried by `PlayerState.Error` when a load did not settle within `AudioPlayerConfig.loadTimeout`; `timeout` is the
bound that elapsed. Never thrown out of `prepare`, and not a `CancellationException`, so "the source did not load in
time" is distinguishable from "the caller went away". The constructor is public so a consumer's own fakes can build
one. *Since 7.0.0.*

---

## `PlaybackRefusedException`

```kotlin
public class PlaybackRefusedException(domain: String? = null, code: Long? = null, cause: Throwable? = null) :
    IllegalStateException
```

The system refused to start a loaded source; read it from `AudioPlayer.playRefusalFlow`. The source stays loaded and the
state is `Paused`, so `play()` may be tried again. `val playRefusalFlow: StateFlow<PlaybackRefusedException?>` is set
before that state is published and is `null` again on the next `play`, `prepare`, `unload` and `release`. Only the iOS
player reports it today. *Since 8.0.0.*

A playback `Error` keeps the session hold until `unload`, `prepare` or `release`, and leaves `playRefusalFlow` as it was.

---

## `RepeatMode`

```kotlin
public enum class RepeatMode { Off, One }
```

| Case | Meaning |
|---|---|
| `Off` | Stop at the end: the state becomes `Completed`. The default. |
| `One` | Start the same source over from `0` without passing through `Completed`. Only a source that was playing restarts; a completion reported while paused rewinds to `0` and stays paused. The restarted source plays at the chosen speed, also on a platform that resets the rate when it starts. Not gapless: a short gap is possible while the platform restarts. |

More modes may be added in a minor release, so a `when` over it needs an `else` branch. *Since 7.0.0.*

---

## `@ToolkitInheritanceApi`

Declared in `kmptoolkit-core` as `io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi` (see the
[`kmptoolkit-core` API reference](../kmptoolkit-core/04-api-reference.md#toolkitinheritanceapi)).
`kmptoolkit-audio-player` exposes `kmptoolkit-core` as an `api` dependency, so the import resolves with no build
change. It marks, through `@SubclassOptInRequired`, `AudioPlayer` (and the video player's interfaces): implementing
one outside the library is a compile error unless the class opts in with `@OptIn(ToolkitInheritanceApi::class)`,
which is accepting that a new abstract member in any release may break it.

---

## Factories

### Common

```kotlin
public fun createAudioPlayer(
    engine: PlaybackEngine,
    config: AudioPlayerConfig = AudioPlayerConfig(),
    coroutineContext: CoroutineContext = Dispatchers.Default,
): AudioPlayer
```

For a caller-supplied engine — a test fake, or your own backend. The returned player **takes
ownership** of `engine`: it installs itself as the listener and releases the engine from its own
`release()`. One engine per player.

`coroutineContext` hosts the position-polling coroutine only; pass a `TestDispatcher` to make polling
deterministic in tests.

### Desktop (`jvmMain`, engine artifacts)

The core module has no desktop factory. Each engine artifact is JVM-only and ships one:

| Artifact | Factory | Probe | Failure type |
|---|---|---|---|
| `kmptoolkit-audio-player-javafx` | `createJavaFxAudioPlayer(config, coroutineContext = Dispatchers.Default, classLoader = null, assetDirectories = emptyList())` | `isJavaFxAudioPlayerAvailable()` | `JavaFxAudioPlayerException.RuntimeUnavailable` |
| `kmptoolkit-audio-player-vlcj` | `createVlcjAudioPlayer(config, coroutineContext = Dispatchers.Default, vlcArgs = emptyList(), classLoader = null, assetDirectories = emptyList())` | `isVlcAudioPlayerAvailable()` | `VlcAudioPlayerException.Unavailable`, `.Playback` |

Creating a player touches no native code; a missing runtime arrives on the first `prepare` as `Error(<failure type>)`.
`classLoader = null` means the calling thread's context class loader, else the library's. The probes block their
caller (up to about 10 s while JavaFX starts the toolkit the first time; while VLC is searched for and loaded), so
call them off the UI thread. The full reference is in each artifact's own `04-api-reference.md`
([javafx](../kmptoolkit-audio-player-javafx/04-api-reference.md), [vlcj](../kmptoolkit-audio-player-vlcj/04-api-reference.md)).

### Android (`androidMain`)

```kotlin
public fun createAudioPlayer(
    context: Context,
    config: AudioPlayerConfig = AudioPlayerConfig(),
    coroutineContext: CoroutineContext = Dispatchers.Default,
): AudioPlayer
```

Backed by `android.media.MediaPlayer`. Only `context.applicationContext` is retained, so a player
outliving its screen cannot leak an `Activity` — it still has to be released.

### iOS (`iosMain`)

```kotlin
public fun createAudioPlayer(
    config: AudioPlayerConfig = AudioPlayerConfig(),
    assetBundle: NSBundle = NSBundle.mainBundle,
    assetSubdirectories: List<String> = emptyList(),
    managesAudioSession: Boolean = true,
    coroutineContext: CoroutineContext = Dispatchers.Main,
    resumeOtherApps: Boolean = true,
): AudioPlayer
```

Backed by `AVFoundation.AVPlayer`.

- `assetBundle` / `assetSubdirectories` — where `AudioSource.Asset` is looked up: the bundle root
  first, then each subdirectory in order. Compose Multiplatform apps pass
  `listOf("compose-resources")`.
- `managesAudioSession` — whether to hold the shared `AVAudioSession` for playback, from the first `play()` until the
  source is unloaded or released.
  See [`05-platform-notes.md`](05-platform-notes.md) before turning it off, and before leaving it on
  in an app that also records.
- `resumeOtherApps` (iOS, since 8.0.0) — whether another app's music that the player stopped is told it may go on
  once the player lets go of the session. See [platform notes](05-platform-notes.md).
- `coroutineContext` — hosts the position-polling coroutine. Defaults to `Dispatchers.Main` (it was
  `Dispatchers.Default` before 4.0.0): `AVPlayer` is created on the main thread and documents no
  thread safety, so it is read from the same thread that should drive it. Call the transport
  functions from the main thread too. Position updates need a free main thread (a running main run
  loop); pass `coroutineContext = Dispatchers.Default` to restore the 3.0 behavior.

---

## `PlaybackEngine`

```kotlin
public interface PlaybackEngine
```

The platform seam. Implement it to back `AudioPlayer` with something other than `MediaPlayer` /
`AVPlayer` / a desktop engine; it holds no state machine of its own.

| Member | Contract |
|---|---|
| `fun setListener(listener: PlaybackEngineListener?)` | Installs or (with `null`) detaches the event sink. |
| `suspend fun load(source: AudioSource)` | Loads and suspends until playable. **Throws to report failure**, leaving nothing playable behind. Must honor cancellation, return promptly after it however long the platform takes to create, open, prepare or tear down the source (a platform call documented as returning at once may run in place), and leave nothing loaded when cancelled; must work again after `release()`. Never called while a previous `load` is still running. The player bounds it with `loadTimeout`, so an engine needs no timer of its own. |
| `fun start()` / `fun pause()` | Start/suspend output. Must tolerate arriving in an unexpected platform state and must not throw. |
| `fun seekTo(positionMs: Long)` | Move the playhead. Must not throw. Never negative and never above `Long.MAX_VALUE / 1_000_000`; clamped to `0..durationMs` while the length is known. While `durationMs()` is `0` a relative skip passes its target unclamped by the length: an engine whose platform takes a narrower type must saturate, not truncate. *The upper cap since 7.0.0.* |
| `fun setSpeed(speed: Float)` | Set the rate; the caller has already clamped the value into the player's range. Must not throw: a rate the platform refuses is ignored. |
| `fun setVolume(volume: Float)` | Effective output volume `0f..1f` (the player folds mute in as `0f`). Applies to the loaded source and every later one until changed. Must not throw. **Abstract.** *Since 7.0.0.* |
| `fun setLooping(looping: Boolean)` | While `true` the engine restarts at the end and **never reports `onCompleted`**. Applies to the loaded source and every later one. Must not throw. **Abstract.** *Since 7.0.0.* |
| `fun durationMs(): Long` / `fun positionMs(): Long` | Cheap and non-blocking (polled every `positionUpdateIntervalMs`): a thread-confined engine answers from cached values, one whose platform reads in place from any thread may read it. Return `0` when unknown, never negative. |
| `val supportedSpeedRange: ClosedFloatingPointRange<Float>` | The rates the engine can reproduce; read once at `createAudioPlayer`, so it must be constant. Default: `0f..Float.POSITIVE_INFINITY` (any rate). A range with a `NaN` or negative bound, an infinite lower bound, no positive rate (`0f..0f`) or an empty one makes `createAudioPlayer` throw `IllegalArgumentException`. *Since 7.0.0.* |
| `fun release()` | Take the loaded source out of service before returning (no report for it afterwards); a native teardown that can block finishes on a thread the engine owns. The engine stays reusable. **Must be idempotent**, and safe after a failed `load`. |
| `fun dispose()` | Free what the engine keeps across sources. Called exactly once, from `AudioPlayer.release()`, after the last `release()`; nothing is called afterwards. Default: no-op, truthful for an engine whose `release()` frees everything. *Since 7.0.0.* |

```kotlin
public interface PlaybackEngineListener {
    public fun onCompleted()
    public fun onFailed(cause: Throwable)
    public fun onBufferingChanged(isBuffering: Boolean)   // abstract, since 7.0.0
    public fun onStartRefused(refusal: PlaybackRefusedException)   // default: ignores, since 8.0.0
}
```

For what an engine cannot report by returning. Failures raised *while loading* are thrown from `load` instead
(`onFailed` is also honoured when it arrives after `load` returned but before the player published `Ready`; the player
then ends in `Error`, never `Ready`). `onCompleted` is never reported while looping. `onBufferingChanged` feeds
`isBufferingFlow`; a stall reported while the source is still loading is held until the load settles. An engine whose
platform does not let `start()` begin reports `onStartRefused` instead of throwing; the player then pauses the engine and
settles on `Paused`.

### The engine contract

What the player relies on, written down since 7.0.0 so that an engine can be built to it without reading the player:

- **Threading.** Any method may be called from any thread (the app's, the poller's, the thread an event was reported
  on), never two at once. An engine confined to one thread marshals onto it. The listener may be called from any
  thread, including from inside one of the engine's own methods and while the engine holds a lock of its own.
- **Calling the player from inside a method.** A call to the `AudioPlayer` made from inside one of the engine's methods
  (an app callback forwarded synchronously, an error handler that releases the player) runs after the player's current
  transition, the same way a listener report made from there does, and returns before it has taken effect; what it
  throws is dropped. `load` is the exception (it runs outside the player's transitions), and so is `prepare`, which is
  not delayed. Each such call runs after the one before it, so none deepens the stack; a method that makes the player
  call that same method again every time (a `seekTo` that calls `seekTo`) loops forever, and only the engine can end
  that loop.
- **After `release()` returns, the listener is never called**, including callbacks queued on a platform thread; a call
  already running on another thread has returned by then.
- **No blocking.** Every method except `load` returns without waiting for native work (no blocking I/O, no wait for a
  load, a release or another thread). A native teardown that can block (`release()`) runs on a thread of the engine's. The getters are cheap: a thread-confined engine answers from cached values, one
  whose platform reads in place from any thread may read it.
- **Bounded unwind.** `load` returns promptly when cancelled; it never waits for the platform's slow work (open, preparation, teardown), while a call the platform documents as returning at once may run in place; work it abandons frees its own resources when it
  finishes. The player never runs two loads on one engine and waits for a cancelled one to unwind, so an engine that
  ignores cancellation wedges its own player's next `prepare` (documented, not defended against).
- **Throwing calls.** If a method throws despite the rules, the player settles instead of wedging: a failing `prepare`
  step ends in `Error`; `release()` leaves the player `Idle` and disposed, then rethrows; `unload()` leaves it
  `Idle`, then rethrows (when the teardown waits for an abandoned load to unwind, it finishes after `release()` has returned and what the engine throws then is dropped); a throwing position or completion read ends in `Error`, also one made inside `play()`,
  `pause()` or `stop()` after the engine was already driven (the caller still gets the engine's exception, and the
  player never stays `Playing` or `Ready` over an engine doing the opposite of what the state says).
- **A completion describes the playhead when it was reported.** While the engine is not started (after `load`, after
  `pause`, after it stopped at its end) its playhead moves only by `seekTo`, and an end is reported only for a playhead
  at the end: one that played there while started, or that a `seekTo` onto the end put there. An end reported while the
  engine is not started is therefore one it reached before (its platform posted it before the pause), and
  `positionMs()` reads the end until the next `seekTo`. Do not report it synchronously from inside `seekTo`
  unless the seek lands on the end. The player can drop a completion as stale only when it hears it before the superseding call returns, so an engine
  that hands its calls or its events to another thread must not report an end that a `seekTo` away from the end,
  already called, has superseded (even if that seek has not been applied yet). A seek made on another thread while the
  engine is already reporting an end (it has decided to and is calling the listener) does not supersede that end,
  because no method but `release()` waits for a listener call; the player may then publish it. A seek made before that
  decision, or on the thread the engine reports on, is never affected. A completion reported before a seek away from the end is dropped by the player;
  if the player was `Playing` it calls `start()` and the speed again, so an engine that stops at its end resumes from
  the seek target. While the length is unknown the player cannot tell the end from the target, so a completion reported
  from inside `seekTo` is taken as the engine's word that the seek landed on the end and is kept: a relative skip past the
  real end of such a source completes. The position a seek publishes follows the same reading: with no length the player
  cannot clamp, so it publishes what `positionMs()` reports after the `seekTo` (the clamped end, or the unmoved playhead of an
  engine that ignored the seek); with a known length the player's own clamp is the published position. With no length
  known, only a skip that does not move the playhead back can land on the real end: a seek that moves it back
  (`seekBackward`, an absolute seek, which is clamped to `0` then, `replay()`) supersedes any end reported meanwhile, also
  one reported on another thread while the seek ran. With no length known the player cannot see that a paused playhead
  sits at the end, so `play()` starts the engine where it is, without rewinding; an end the engine reports for that
  playhead then ends the playback in `Completed`, also one raised before that `play()` and heard after it.
- **Settings stick.** `setVolume` and `setLooping` apply to every later source until changed; the player also pushes
  them again before it publishes `Ready`, so an engine that forgets them on a new load does not lose them.
- **Reusable after `release()`.** `unload()` releases the engine and a later `prepare` loads into the same one.

---

## Constants

| Symbol | Value |
|---|---|
| `DEFAULT_SEEK_AMOUNT_MS` | `10_000L` — default skip for `seekForward` / `seekBackward` |

---

## Live playback types (`...audio.player.live`)

*Since 8.0.0.* Factories:

```kotlin
// Android
public fun createLiveAudioPlayer(context: Context, config: LivePlaybackConfig, coroutineContext: CoroutineContext = Dispatchers.Default): LiveAudioPlayer
// iOS
public fun createLiveAudioPlayer(config: LivePlaybackConfig, managesAudioSession: Boolean = true, coroutineContext: CoroutineContext = Dispatchers.Default): LiveAudioPlayer
// desktop JVM
public fun createLiveAudioPlayer(config: LivePlaybackConfig, backend: DesktopAudioBackend = DesktopAudioBackend.AUTO, coroutineContext: CoroutineContext = Dispatchers.Default, applicationName: String? = null): LiveAudioPlayer
```

| Type | Meaning |
|---|---|
| `LiveAudioPlayer` | plays PCM the app pushes: `start`, `write`, `writePcm16`, `writeAll`, `writeAllPcm16`, `pause`, `resume`, `flush`, `drain`, `release` (also as `close`); `state`, `bufferedFrames`, `events`; implementing it needs `@OptIn(ToolkitInheritanceApi::class)` |
| `LiveAudioFormat`, `LivePlaybackConfig` | 8000..192000 Hz, 1..8 channels; `startThreshold` in 0..`bufferCapacity`; `volume` 0..1; `otherApps` and `builtInOutput` below |
| `LivePlaybackUsage`, `UnderrunPolicy` | what the playback is for, and what an empty queue does |
| `LivePlaybackState`, `LivePlaybackEvent`, `AudioOutputKind` | lifecycle and events with frame positions; `OutputChanged` names the output with the type the recorder uses |
| `LiveResult`, `LivePlaybackError` | typed outcomes (`UnsupportedFormat` carries the `Unsupported` reason of kmptoolkit-core); `getOrNull()`, `errorOrNull()`, `isSuccess` |
| `DesktopAudioBackend` (`jvm`) | which desktop implementation to use |

`LivePlaybackConfig.otherApps` (`OtherAppsAudio?`, in `kmptoolkit-core`, the type the recorder's `PlaybackPolicy` uses)
is what starting asks of other apps' audio: `null` (default: media stops it, a conversation pauses it), `STOP`, `PAUSE`,
`DUCK`, `MIX` (nothing is asked, and on Android no interruption is told, a phone call included). Android and iOS follow
all of them (iOS only with `managesAudioSession = true`; with an app-owned session it takes `null`); desktop takes
`null` and `MIX` (it asks nothing either way). Anything else fails `start` with
`LivePlaybackError.UnsupportedOtherApps(otherApps, reason)`. The suite's Android recorder and live players share one
focus request, so none of them takes it from another.

`LivePlaybackConfig.builtInOutput` (`BuiltInOutput`, default `LOUDSPEAKER`) is where a `VOICE_COMMUNICATION` player is
heard when no headset is connected; a recording's `PlaybackPolicy` decides while the recorder holds the microphone.
`EARPIECE` needs that usage and an earpiece (on iOS also a library-managed session), otherwise `start` fails with
`LivePlaybackError.UnsupportedOutput(output, reason)`; desktop takes `LOUDSPEAKER` only.

`LiveOutputEngine` and `LiveRenderSource` are `@ToolkitInternalApi`.

### `createLiveAudioPlayer(engine, config, coroutineContext)`

`@ToolkitInternalApi`, for the platform factories and test doubles. The player keeps a queue of at most
`bufferCapacity`; `write` and `writePcm16` never block and return the array elements (samples, or bytes) they accepted, in whole frames;
`writeAll` (`Float`, `Short`) and `writeAllPcm16` suspend until all are queued. `start` leads to `Buffering` until `startThreshold` is queued, then `Playing`. A pull that finds too little
emits `Underrun(position, frames)`; with `PAUSE_UNTIL_THRESHOLD` the player then buffers again. `drain` plays what is
queued and ends in `Ended`; `flush` drops it. An interruption pauses the player, a draining one too (`drain` then
returns `IllegalState(Paused)`); it is reported and never resumed by itself. Control calls are thread-safe.

