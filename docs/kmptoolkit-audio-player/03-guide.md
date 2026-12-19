# kmptoolkit-audio-player — Guide

Scenarios in rough order of how soon you will hit them.

## The state machine

Seven states, and the transitions between them are the module's whole contract:

```
                prepare()            play()
   Idle ──────► Preparing ─────► Ready ─────► Playing ──┐
    ▲               │              ▲            │  ▲    │ end of source
    │               │ failure      │ stop()     │  │    ▼
    │               ▼              └────────────┤  └── Completed
    │            Error ◄─── failure during playback     │
    │                                     pause()│      │ seekTo()
release()                                        ▼      │
    └───────────────────────────────────────── Paused ◄─┘
```

Reading it as code:

| From | Call | To |
|---|---|---|
| any | `prepare(source)` | `Preparing` → `Ready`, or `Error` |
| `Ready` / `Paused` / `Completed` | `play()` | `Playing` |
| `Playing` | `pause()` | `Paused` |
| any playable | `stop()` | `Ready`, playhead at `0` |
| `Completed` | `seekTo(n)` | `Paused` |
| `Playing` | end of source | `Completed` |
| any playable | `replay()` | `Playing` from `0` |
| any | `unload()` | `Idle`, ready for another `prepare` |
| any | `release()` | `Idle`, permanently |

`isPlayable` is the predicate that decides whether a transport call does anything: `Ready`,
`Playing`, `Paused` and `Completed` are playable, the rest are not. Every transport call on a
non-playable state is silently ignored — a tap while a stream is still buffering is not an error
worth propagating.

## Handling errors

`prepare` never throws for a load failure. It reports:

```kotlin
player.prepare(AudioSource.Remote(url))

when (val state: PlayerState = player.stateFlow.value) {
    is PlayerState.Ready -> player.play()
    is PlayerState.Error -> when (state.cause) {
        is AudioPlayerLoadTimeoutException -> showRetry()   // did not load within loadTimeout
        is IOException -> showRetry()          // unreachable, decode failed
        is IllegalArgumentException -> showBroken()   // bad URL, asset not in the bundle
        else -> showGeneric()
    }
    else -> Unit
}
```

The `Throwable` is the platform's own, passed through untouched: an `IOException` from Android's
`MediaPlayer`, an `IllegalStateException` describing the `AVPlayerItem` failure on iOS. Match on
types you care about and fall through on the rest — the exact types a platform produces are not part
of this module's compatibility promise.

A source that does not settle within `AudioPlayerConfig.loadTimeout` is a failure too, see
[Load deadline](#load-deadline): `Error(AudioPlayerLoadTimeoutException)`.

A failure *after* loading succeeded — a stream that dies mid-track — arrives the same way, as
`PlayerState.Error`, at whatever moment the platform notices.

Recovering means preparing again. There is no `retry()`: the source you want to retry with is
information only you have.

### A play the system refuses

On iOS the system may refuse to start a loaded source, during a phone call for example. That is not an `Error`: the
player is `Paused`, the source stays loaded, and `playRefusalFlow` holds the `PlaybackRefusedException`. Offer `play()`
again. The state can read `Playing` for a moment before the refusal arrives, so react to `playRefusalFlow`, not to the
state right after `play()`.

For a playlist, keep one player and `prepare` the next source: the session and the music of other apps are then left as
they are between two tracks.

```kotlin
player.playRefusalFlow.collect { refusal: PlaybackRefusedException? ->
    if (refusal != null) showCannotPlayNow()
}
```

## The release contract

A player owns a native handle and a polling coroutine, and garbage collection reclaims neither.

**Who releases:** whoever created it. A screen that creates a player in `onCreate` releases it in
`onDestroy`; a component that creates one per voice note releases it when that note scrolls away.
Handing an `AudioPlayer` to a collaborator does not transfer that duty unless you say so.

**When you get it wrong, nothing crashes.** The three failure modes people actually hit are all
defined:

```kotlin
player.release()
player.release()     // no-op — the engine is freed exactly once
player.play()        // no-op — a stray tap after teardown does nothing
player.seekTo(500)   // no-op
player.setVolume(0.5f) // recorded in volumeFlow, reaches no engine
```

Settings calls are the one difference: settings belong to the player, so their flows still record what you set, but
nothing reaches the platform.

`release()` frees the native handle immediately, or as soon as a load still running on the platform
has unwound: a blocking `setDataSource` on Android cannot be interrupted, and the handle is never freed
under it. If the engine itself throws while freeing, the player still ends `Idle` and the engine is disposed
(`unload()` also ends `Idle`), and then the exception is rethrown (when the teardown waits for an abandoned load to unwind, it finishes after `release()` has returned and what the engine throws then is dropped), so a failing native `release` is visible
without leaving the player half torn down.

```kotlin
player.release()
player.prepare(source)
player.stateFlow.value   // PlayerState.Error(AudioPlayerReleasedException)
```

`prepare` is the one call that reports rather than ignores, because a caller genuinely waits on it —
a silent no-op there is indistinguishable from a hang.

A released player cannot be revived; construct another one.

## Unloading a long-lived player

Some players are meant to outlive the screens that use them — one instance in a DI container that a
reader screen, a review screen and a background service all borrow. Releasing it when a screen goes
away would kill it for the next one; never freeing it would keep a decoder and a network stream
alive for nothing. `unload()` is the call in between:

```kotlin
override fun onDestroy() {
    player.unload()   // native handle freed, state Idle, player still usable
}

// later, another screen:
player.prepare(AudioSource.File(path))   // works exactly as on a fresh player
```

It keeps the speed, volume, mute and repeat settings, abandons a `prepare` still in flight (that call returns without touching
the state), and drops a completion or failure the platform had already posted. The player itself is
still released exactly once, by whoever owns it — for a process-wide instance, usually never.

## Replacing a load in flight

A `prepare` that arrives while another is still loading replaces it. The older load is cancelled,
and the newer one starts only after the older one has finished unwinding, so the platform never has
two sources loading on one handle. The replaced call returns normally without writing any state —
the caller that replaced it owns the outcome:

```kotlin
scope.launch { player.prepare(ayah1) }   // returns quietly once replaced
scope.launch { player.prepare(ayah2) }   // settles on Ready or Error for ayah2
```

This is what makes "skip to the next track" safe to call from anywhere without first cancelling the
coroutine that loaded the current one.

A `prepare` after an earlier one (loaded, completed or failed) frees the engine's source first, unless an `unload`, a
cancellation or a timeout already freed it, through
`PlaybackEngine.release()`, before the new one loads — the same rule the video player follows. What the
replaced source's engine reports from then on (a late completion, a failure, a stall) is dropped and can never
complete, fail or stall the new one. `FakePlaybackEngine.releaseCount` counts that release too.

**`use { }` works**, since `AudioPlayer` is `AutoCloseable` and `close()` is `release()`:

```kotlin
createAudioPlayer(context).use { player: AudioPlayer ->
    player.prepare(AudioSource.Asset("chime.mp3"))
    player.play()
    player.stateFlow.first { it is PlayerState.Completed }
}
```

Useful for a short cue you play to its end; a screen-scoped player outlives any single block, so
release it from the lifecycle callback instead.

## Cancellation

`prepare` is the only suspending call, and it honors cancellation. If the coroutine that called it
goes away mid-load — a `LaunchedEffect` whose key changed, a scope that was cancelled — the
half-loaded engine is released, the state returns to `Idle` (playhead `0`, no polling, also when the
caller was already cancelled as it called `prepare`), and the `CancellationException`
propagates.

```kotlin
LaunchedEffect(url) {
    player.prepare(AudioSource.Remote(url))   // cancelled cleanly when url changes
    player.play()
}
```

On iOS a cancelled `prepare` also lets the audio session go, so other apps' music comes back for a moment. Where the
next source follows at once (a playlist), do not cancel: keep one coroutine and let the newer `prepare` replace the
older one.

```kotlin
LaunchedEffect(player) {
    snapshotFlow { url }.collect { next ->   // url is Compose state
        launch { player.prepare(AudioSource.Remote(next)) }
    }
}
```

`Idle`, not `Error`: nothing failed, the caller simply left. Reserving `Error` for real failures is
what lets a UI show a retry button on `Error` without also showing one after every navigation.

Rapid switching is safe too: the engine only ever runs one load at a time, even when a middle
`prepare` is cancelled while a newer one and the first are still waiting on each other — a load
starts only after every load before it has fully unwound.

## Seeking and scrubbing

Positions are milliseconds and are always clamped — `seekTo(-1)` goes to `0`, `seekTo(Long.MAX_VALUE)`
goes to the end. A scrubber can therefore forward raw values without range checks:

```kotlin
fun onScrub(fraction: Float) {
    val duration: Long = player.stateFlow.value.duration ?: return
    player.seekTo((duration * fraction).toLong())
}
```

`seekForward()` / `seekBackward()` default to ten seconds (`DEFAULT_SEEK_AMOUNT_MS`); pass an
explicit amount for a different skip button.

Seeking out of `Completed` lands in `Paused`, not `Completed` — once the playhead has moved off the
end, "completed" no longer describes the player, and `progress` would otherwise keep reading `1f`
with the playhead at zero.

## Playback speed

```kotlin
player.setPlaybackSpeed(1.5f)
player.playbackSpeedFlow.value   // 1.5f — the clamped value actually in effect
player.playbackSpeedRange        // the rates setPlaybackSpeed accepts, for a speed menu
```

Out-of-range values are clamped rather than rejected, so a UI offering fixed speed buttons never has
to know the platform's limits. `playbackSpeedRange` is the configured range (`AudioPlayerConfig`,
`0.25f..3.0f` by default) intersected with what the engine can reproduce (`0f..8f` on JavaFX,
`0.03125f..32f` on vlcj, any rate on the phones), so a menu can offer exactly the rates the player accepts. It is
constant for the life of the player. If the two ranges do not overlap, it collapses to the single engine bound
nearest the configured range. An engine that declares an invalid range (an empty one, one with a `NaN` or
negative bound, an infinite lower bound, or no positive rate) makes `createAudioPlayer` throw
`IllegalArgumentException`.

The chosen rate survives `prepare` and `unload`, so a podcast app that loads the next episode keeps the
listener's speed. Collect `playbackSpeedFlow` instead of mirroring the speed in your own state; the old
`playbackSpeed` property still works but is deprecated.

The rate is pushed to the platform only while playing and applied again on every `play()`. Both
`MediaPlayer` and `AVPlayer` treat "set a non-zero rate" as "start playing", so applying it to a
paused player would silently turn a speed change into playback.

## Volume and mute

```kotlin
player.setVolume(0.5f)        // clamped to 0f..1f; NaN is ignored
player.setMuted(true)         // silences output, keeps the volume
player.setMuted(false)        // back to 0.5f
player.volumeFlow.value       // 0.5f
player.isMutedFlow.value      // false
```

`volumeFlow` is the volume you chose and `isMutedFlow` is separate: muting does not change `volumeFlow`, so a
slider keeps its position and unmuting restores it. The engine receives one number, the effective volume (`0f`
while muted). Both settings survive `prepare` and `unload`, are applied to a new source before it is `Ready`, and
reach the engine at once while a source is loaded. Volume is linear and never above full scale: nothing amplifies.

## Repeat

```kotlin
player.setRepeatMode(RepeatMode.One)   // loop the loaded source
player.setRepeatMode(RepeatMode.Off)   // the default: end in Completed
```

Under `RepeatMode.One` a source that was playing starts over from `0` at its end and the state **never becomes
`Completed`**. A source that was paused when the end was reported (a completion that raced a `pause()`) rewinds to
`0` and stays paused. The restart is not gapless: a short gap is possible while the platform restarts. The mode
survives `prepare` and `unload` and takes effect for the source already loaded.

## Buffering

`PlayerState.Preparing` means "loading, no duration yet". It no longer claims to cover a stall in the middle of
playback; that is `isBufferingFlow`:

```kotlin
player.isBufferingFlow.collect { buffering: Boolean ->
    spinner.isVisible = buffering
}
```

A stall does not change `stateFlow`: a player waiting for data stays `Playing`. The flow is `false` whenever no
source is loaded and is reset to `false` on `Completed`, `Error`, `unload`, `release` and every new `prepare`. A
stall reported while the source is still loading is held and published when the load settles.

Where the signal comes from: `MediaPlayer`'s buffering info events on Android, `AVPlayer`'s waiting-to-play
status on iOS, JavaFX `STALLED` and VLC's buffering events on desktop.

## Load deadline

`prepare` is bounded by `AudioPlayerConfig.loadTimeout`, **30 seconds by default, on every platform and for every
engine** (a few desktop load steps cannot be cut short, see the
[platform notes](05-platform-notes.md#the-load-deadline-everywhere)). A source that has not settled by then is abandoned: the engine's load is cancelled, nothing stays loaded,
and the state becomes `Error(AudioPlayerLoadTimeoutException)`; the call itself returns normally. It used to
wait without bound on Android and iOS, so a wrapper that only added a deadline is now redundant:

```kotlin
val player: AudioPlayer = createAudioPlayer(
    context = context,
    config = AudioPlayerConfig(loadTimeout = 10.seconds),     // a stricter deadline for this player
)

// Before: withTimeoutOrNull(10.seconds) { player.prepare(source) }
player.prepare(source)
val state: PlayerState = player.stateFlow.value
if (state is PlayerState.Error && state.cause is AudioPlayerLoadTimeoutException) showRetry()
```

`Duration.INFINITE` disables the bound and starts no timer; zero and negative values are rejected. A caller can
still wrap one call in `withTimeoutOrNull(...)` for a shorter deadline: cancellation returns the player to `Idle`,
exactly as before. Unit tests that run a real platform engine under `runTest` need `loadTimeout =
Duration.INFINITE`, because the deadline runs on virtual time there.

Do not pass `INFINITE` with the JavaFX engine: see [`05-platform-notes.md`](05-platform-notes.md#desktop).

## Desktop assets

On the JVM `AudioSource.Asset(path)` is a **classpath resource**, looked up on the class loader of the player
(`classLoader` parameter; by default the calling thread's context class loader, else the library's). The factories'
`assetDirectories` are classpath prefixes tried in order after the path itself, the counterpart of iOS's
`assetSubdirectories`:

```kotlin
val player: AudioPlayer = createJavaFxAudioPlayer(assetDirectories = listOf("sounds", "composeResources/files"))

player.prepare(AudioSource.Asset("chime.mp3"))   // tries chime.mp3, then sounds/chime.mp3, then composeResources/files/chime.mp3
```

A leading `/` is ignored. If no candidate exists the engine reports `FileNotFoundException` through
`Error`. JavaFX plays a resource packed in a jar through a `jar:` URL; vlcj copies it to a temporary file first
(see the platform notes).

## Tuning the position poll

```kotlin
val player: AudioPlayer = createAudioPlayer(
    context = context,
    config = AudioPlayerConfig(positionUpdateIntervalMs = 33L),   // ~30 fps for a waveform
)
```

The default is 100 ms. Each tick reads the platform's position once and updates two `StateFlow`s;
polling stops entirely whenever the state is not `Playing`, so a paused player costs nothing.

If a component only draws a scrubber, collect `playbackPositionFlow` instead of `stateFlow` — it
changes on position ticks only.

## Two sounds at once

One player plays one source. For overlapping audio, create two players and release both:

```kotlin
val music: AudioPlayer = createAudioPlayer(context)
val effects: AudioPlayer = createAudioPlayer(context)
```

The donor this was ported from solved the same need with a second, named DI binding. With a plain
factory function there is nothing to name — call it twice.

## Bringing your own engine

`PlaybackEngine` is the seam the built-in players sit on, and it is public. Implement it to keep this
state machine while changing the backend:

```kotlin
class ExoPlaybackEngine(context: Context) : PlaybackEngine {
    override suspend fun load(source: AudioSource) { /* … */ }
    override fun start() { /* … */ }
    override fun setVolume(volume: Float) { /* player.volume = volume */ }
    override fun setLooping(looping: Boolean) { /* player.repeatMode = if (looping) REPEAT_MODE_ONE else REPEAT_MODE_OFF */ }
    // report stalls with listener?.onBufferingChanged(true / false)
    override fun dispose() { /* free what outlives a source: a thread, a pool, a native instance */ }
    // …
}

val player: AudioPlayer = createAudioPlayer(engine = ExoPlaybackEngine(context))
```

Read `PlaybackEngine`'s KDoc before you start. The rules that matter most:

- `release()` takes the loaded source out of service before it returns and never runs a teardown that can block on the
  caller's thread; it keeps the engine reusable and must be idempotent; `dispose()` frees what the
  engine keeps across sources and is called exactly once, last, from the player's `release()`.
- The listener must never fire after `release()` returns, and may be called from any thread, including from inside
  one of your own calls and while you hold a lock of your own.
- Any method may be called from any thread, never two at once. An engine confined to one thread marshals onto it.
- A call to the `AudioPlayer` made from inside one of your methods (other than `load`) runs after the player's current
  transition, like a listener report made from there: it returns before it has taken effect, and what it throws is
  dropped. `prepare` is not delayed. Each such call runs after the one before it, so none deepens the stack; a method
  that makes the player call that same method again every time (a `seekTo` that calls `seekTo`) loops forever, and only
  the engine can end that loop.
- `load()` reports failure by throwing, honors cancellation and returns promptly after it, however long the platform takes to open, prepare or tear down the source (calls the platform documents as returning at once may run in place). The player bounds every
  load with `loadTimeout`, so the engine needs no timer of its own.
- While you are not started (after `load`, `pause`, or your own end) your playhead moves only by `seekTo`; report an end
  only for a playhead at the end.
- State-changing calls (`start`, `pause`, `seekTo`, `setSpeed`, `setVolume`, `setLooping`) tolerate arriving in the
  wrong platform state and do not throw. If one throws anyway the player settles instead of wedging.
- `seekTo` receives at most `Long.MAX_VALUE / 1_000_000` and is never negative.
- `setLooping(true)` means the engine restarts at the end and never reports `onCompleted`.
- A completion describes the playhead when it was reported: do not report it synchronously from inside `seekTo` unless
  the seek lands on the end. The player can drop a completion as stale only when it hears it before the superseding
  call returns, so an engine that hands its calls or its events to another thread must not report an end that a
  `seekTo` away from the end, already called, has superseded (even if that seek has not been applied yet). A seek made
  on another thread while the engine is already reporting an end (it has decided to and is calling the listener) does
  not supersede that end, because no method but `release()` waits for a listener call; the player may then publish it.
  A seek made before that decision, or on the thread the engine reports on, is never affected. When the player drops a
  stale completion while playing it calls `start()` again.

Override `supportedSpeedRange` when your backend cannot do every rate; the default is any rate. The full contract is
in [`04-api-reference.md`](04-api-reference.md#playbackengine).

The player takes ownership of the engine you pass: it installs itself as the listener and releases
the engine from its own `release()`, then calls `dispose()`. Do not release the engine yourself, and do not share one
engine between two players.

## Live playback

`LiveAudioPlayer` (since 8.0.0, package `...audio.player.live`) plays PCM the app pushes: a network stream, synthesized
speech, or the chunks of a recording. It is independent of `AudioPlayer`, which plays files and URLs, and it needs no
engine artifact on any platform.

```kotlin
val config = LivePlaybackConfig(
    format = LiveAudioFormat(sampleRate = 24_000, channelCount = 1),
    startThreshold = 100.milliseconds,
)
val player: LiveAudioPlayer = createLiveAudioPlayer(context, config) // no context on iOS and desktop

player.start()                        // Buffering until startThreshold is queued, then Playing
incoming.collect { samples: FloatArray -> player.writeAll(samples) }
player.drain()                        // play what is queued, then Ended
player.release()
```

- **Feeding it.** Samples are interleaved `Float` or `Short`, or little-endian 16-bit PCM bytes (`writePcm16`), in whole
  frames. `write` never blocks and returns how many array elements (samples, or bytes) it accepted, so that
  `offset += written.value` goes on with the rest; it is fewer than offered when the queue (`bufferCapacity`) is full.
  `writeAll` and `writeAllPcm16` suspend until everything is queued. You may write before `start`.
- **A queue that runs dry** is reported as `LivePlaybackEvent.Underrun`. `UnderrunPolicy.PLAY_SILENCE` keeps the output
  running; `PAUSE_UNTIL_THRESHOLD` goes back to `Buffering` until the start threshold is queued again.
- **Stopping.** `pause` and `resume` keep the queue, `flush` drops it (for example when the user interrupts an
  answer), `drain` plays it out, `release` is final.
- **Interruptions** (a phone call, another app taking the output) pause the player and emit `Interrupted`. It never
  resumes by itself: call `resume` when the app decides to. A `drain` in progress then returns
  `IllegalState(Paused)`.
- **Errors** are values: the control calls return a `LiveResult`, and a failure of the output later is the state
  `Failed`.
- **Events** carry the position in frames and are not replayed: collect `events` before `start`.
- **Two-way conversation.** `LivePlaybackUsage.VOICE_COMMUNICATION` lets the platform's echo cancellation see what is
  played; see the [platform notes](05-platform-notes.md#live-playback) for what each system does with it.

## Common mistakes

- **Holding a player in a DI singleton and never unloading it.** Nothing then frees the loaded
  source, and the native handle lives as long as the process. Either scope the player to the screen
  that uses it and release it there, or keep the singleton and `unload()` it when each screen that
  borrowed it goes away.
- **Calling `play()` right after `prepare()` without checking the state.** `prepare` can end in
  `Error`; `play()` on an `Error` is a no-op, so the UI sits there looking like it is loading.
  Branch on `isPlayable`.
- **Treating `duration == 0` as an error.** It means the platform has not reported a length yet —
  normal for live streams and briefly normal for remote sources.
- **Collecting `stateFlow` from a leaked scope.** The flow never completes, by design. Collect it
  from a scope that is cancelled with the screen.
- **Releasing a shared player from one of its screens.** `release()` is permanent; the next screen's
  `prepare` reports `AudioPlayerReleasedException`. Use `unload()` for a player you do not own.

## Read next

- [`04-api-reference.md`](04-api-reference.md) — every public symbol
- [`05-platform-notes.md`](05-platform-notes.md) — permissions, cleartext HTTP, audio sessions, desktop
- [`06-testing.md`](06-testing.md) — `FakePlaybackEngine`
- [`07-migrating-to-7.md`](07-migrating-to-7.md) — coming from 6.x
