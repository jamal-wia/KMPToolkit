# kmptoolkit-audio-player — Testing

Testing code that consumes an `AudioPlayer`, without a device, a simulator, or an audio file. The fixture publishes
`android`, `ios` and `jvm` (since 7.0.0), so the same tests run in a shared module's desktop test source set.

## Why there is a fixture at all

`AudioPlayer` is an interface, so you *could* hand-roll a stub. You should not have to: what your
tests want to exercise is a real player's behavior — that a failed load produces `Error`, that
completion produces `Completed`, that a released player ignores a late tap — and a hand-rolled stub
only reproduces what its author remembered.

Since 7.0.0 a hand-written `AudioPlayer` has to opt in to `@ToolkitInheritanceApi` and implement every member the
interface has, which now includes volume, mute, repeat, buffering and speed flows. Build the double from the real
player instead: `createAudioPlayer(FakePlaybackEngine(), coroutineContext = testDispatcher)`.

`kmptoolkit-audio-player-testing` ships `FakePlaybackEngine`, an in-memory implementation of the
*platform seam* rather than of the player. Feeding it to `createAudioPlayer` gives you the same state
machine that ships to production, with the native part swapped out. Your test then asserts against
real behavior, not against a second implementation of it.

## Add it

```kotlin
kotlin {
    sourceSets {
        commonTest.dependencies {
            implementation("io.github.jamal-wia:kmptoolkit-audio-player-testing:<version>")
        }
    }
}
```

`testImplementation`/`commonTest`, never `implementation`. It is a separate artifact precisely so
nothing test-shaped reaches a consumer's runtime classpath — see
[`docs/01-architecture.md`](../01-architecture.md).

## The shape of a test

```kotlin
@Test
fun `a failed download shows the retry state`() = runTest {
    val engine = FakePlaybackEngine().apply { loadFailure = IOException("offline") }
    val player: AudioPlayer = createAudioPlayer(
        engine = engine,
        coroutineContext = StandardTestDispatcher(testScheduler),
    )
    val viewModel = VoiceNoteViewModel(player)

    viewModel.open("https://example.test/voice.m4a")

    assertEquals(VoiceNoteUi.Retry, viewModel.ui.value)
    player.release()
}
```

Pass a `TestDispatcher` as `coroutineContext`: that is where the position-polling coroutine runs, and
on the test scheduler it advances only when you say so.

## Driving the fake

Nothing moves on its own — there is no wall clock inside, which is what makes these tests instant and
deterministic.

| Member | Use it to |
|---|---|
| `FakePlaybackEngine(durationMs)` / `var durationMs` | Set the duration a load reports. `0` models a source whose length the platform never reports (unknown); a negative duration is refused (constructor and setter). |
| `var loadFailure: Throwable?` | Make the next `prepare` fail with exactly this cause. Set back to `null` to let the next one succeed. |
| `var startRefusal: PlaybackRefusedException?` | While set, `play()` does not start: the player ends `Paused` with it in `playRefusalFlow`. Set back to `null` to let the next one start. *Since 8.0.0.* |
| `var loadDelayMs: Long` | Give the test a window in which to cancel the coroutine that called `prepare`. |
| `advancePositionTo(ms)` / `advancePositionBy(ms)` | Move the playhead, as playback would between two polls; `advancePositionBy` saturates, so a huge amount lands on `durationMs`. `0` = unknown: `advancePositionBy` is not clamped then; neither call produces a negative position. A load, failed or not, stops what was playing before it. |
| `completePlayback()` | Play to the end: playhead to `durationMs`, then `onCompleted`. On an unknown length (`0`) the playhead stays where it is, as on the real engines, and the player completes there. While `isLooping` is `true` it rewinds the playhead to `0` and reports nothing, as a looping platform does (changed in 7.0.0). |
| `failPlayback(cause)` | Fail *after* a successful load — a stream that dies mid-track, or right after `load` returned (the player then ends in `Error`, not `Ready`). Not meant to be called while a load is still running. |
| `FakePlaybackEngine(supportedSpeedRange = ...)` | Give the fake the speed range of the engine it stands for (default: any rate), so a test of a speed menu sees the same `playbackSpeedRange` as production. Read once by `createAudioPlayer`. *Since 7.0.0.* |
| `setBuffering(isBuffering)` | Report a stall (`true`) or its end (`false`) to the player, as a platform would; drives `isBufferingFlow`. *Since 7.0.0.* |
| `val positionMs`, `val isPlaying`, `val appliedSpeed` | Assert what the player asked the platform to do. |
| `val appliedVolume`, `val isLooping` | The effective volume last pushed (`0f` while the player is muted; `1f` initially) and whether looping was last requested. *Since 7.0.0.* |
| `val disposeCount` | How often `dispose()` ran. The player calls it exactly once, from `release()`. *Since 7.0.0.* |
| `val loadedSources` | Every source passed to `load`, in order, including ones that then failed. |
| `val releaseCount`, `val hasListener` | Assert the release contract — see below. `releaseCount` also counts the release of a source that a later `prepare` or an `unload` replaced. |

## Testing volume, repeat, buffering and speed

```kotlin
player.prepare(source)
player.setVolume(0.4f)
player.setMuted(true)
assertEquals(0f, engine.appliedVolume)          // the engine gets the effective volume
assertEquals(0.4f, player.volumeFlow.value)     // the player keeps what the user chose

player.setRepeatMode(RepeatMode.One)
assertTrue(engine.isLooping)

engine.setBuffering(true)
assertTrue(player.isBufferingFlow.value)
```

A `prepare` over a source that is already loaded releases the first through `PlaybackEngine.release()`, so a test
that does `prepare(a); prepare(b); release()` sees `releaseCount == 2`, not `1` (the same holds after a completed or
failed `prepare`; `prepare; release()` and `prepare; unload()` stay at `1`).

The load deadline runs on virtual time here: a `loadDelayMs` longer than `AudioPlayerConfig.loadTimeout` makes
`prepare` end in `Error(AudioPlayerLoadTimeoutException)` once 30 s of virtual time pass (after `advanceTimeBy` when the
`prepare` was launched; a `prepare` called directly in the test body advances virtual time by itself), which is also
how to test your handling of it. Pass `AudioPlayerConfig(loadTimeout = Duration.INFINITE)` for a test that loads through a real platform
engine under `runTest`.

## Observing position updates

The playhead only reaches the player on a poll, so advance virtual time past one interval:

```kotlin
player.prepare(source)
player.play()

engine.advancePositionBy(4_000)
advanceTimeBy(101)                    // one default 100 ms interval

assertEquals(4_000L, player.playbackPositionFlow.value)
player.release()
```

**Release every player your test starts.** A playing player owns a coroutine that delays forever;
`runTest` drains the shared scheduler when the body returns, so a leaked polling loop hangs the run
rather than failing it. A `try`/`finally` helper is the reliable form:

```kotlin
private fun playerTest(
    engine: FakePlaybackEngine = FakePlaybackEngine(),
    body: suspend TestScope.(AudioPlayer) -> Unit,
): TestResult = runTest {
    val player: AudioPlayer = createAudioPlayer(engine, coroutineContext = StandardTestDispatcher(testScheduler))
    try {
        body(player)
    } finally {
        player.release()
    }
}
```

## Testing completion and mid-track failure

```kotlin
player.prepare(source)
player.play()
engine.completePlayback()

assertEquals(PlayerState.Completed(engine.durationMs), player.stateFlow.value)
```

```kotlin
engine.failPlayback(IOException("route lost"))

val state: PlayerState = player.stateFlow.value
assertIs<PlayerState.Error>(state)
assertIs<IOException>(state.cause)
```

## Testing the release contract in your own code

The two things worth asserting about a component that owns a player:

```kotlin
@Test
fun `disposing the component releases the player exactly once`() = runTest {
    val engine = FakePlaybackEngine()
    val component = VoiceNotePlayer(createAudioPlayer(engine, coroutineContext = StandardTestDispatcher(testScheduler)))

    component.dispose()
    component.dispose()

    assertEquals(1, engine.releaseCount)
    assertFalse(engine.hasListener)
}
```

```kotlin
@Test
fun `a tap after disposal does nothing`() = runTest {
    // …
    component.dispose()
    component.toggle()

    assertEquals(PlayerState.Idle, player.stateFlow.value)
    assertFalse(engine.isPlaying)
}
```

## Testing a shared player that is unloaded

A component that borrows a long-lived player should `unload()` it, not release it. The fake tells
the two apart: an unload frees the engine but keeps the listener attached.

```kotlin
component.dispose()

assertEquals(1, engine.releaseCount)
assertTrue(engine.hasListener)                            // still usable — not released
assertEquals(PlayerState.Idle, player.stateFlow.value)

player.prepare(source)                                    // the next borrower
assertIs<PlayerState.Ready>(player.stateFlow.value)
```

## Testing cancellation

```kotlin
val engine = FakePlaybackEngine().apply { loadDelayMs = 500L }
val loading = launch { player.prepare(source) }
runCurrent()
assertEquals(PlayerState.Preparing, player.stateFlow.value)

loading.cancel()
loading.join()

assertEquals(PlayerState.Idle, player.stateFlow.value)   // Idle, not Error — nothing failed
assertEquals(1, engine.releaseCount)                     // the half-loaded engine was freed
```

## Where the fake differs from the real Android engine

The fake models an engine with a source loaded. It does not filter calls the way the platform does, so a
test that drives it directly (not through `createAudioPlayer`) can see six differences from the real
Android engine (`MediaPlayerEngine`). Through an `AudioPlayer` you do not meet them: the player never
makes these calls, or clamps and rewinds first.

| Situation | `FakePlaybackEngine` | Real Android engine |
|---|---|---|
| `durationMs()` with nothing loaded: before any load, after a failed or cancelled load, after `release()` | the configured `durationMs` | `0` (unknown) |
| `start()` or `seekTo(n)` with nothing loaded | `isPlaying` becomes `true`; the playhead moves to `n` | both ignored (there is no platform handle) |
| `seekTo(n)` beyond the length | keeps `n` | clamps to the length |
| `start()` after completion | the playhead stays at the end | restarts from `0` (the player seeks to `0` first, so both mean the same through it) |
| `setSpeed(rate)` while not playing | `appliedSpeed` records it | dropped; the rate is pushed only while playing (the player pushes it again on `play()`) |
| `completePlayback()` or `failPlayback(cause)` after the engine's own `release()`, listener still attached | the listener is called | the listener is never called after a release |

The last row cannot happen through a player: its `release()` detaches the listener first, so a late
completion is ignored (see `completePlayback()` above). Everything else the two engines were compared on — the
outcome of a load that succeeds, fails or is cancelled, `start`, `pause` and `seekTo` inside the length,
playing to the end, an error callback, every call after an error, releasing twice, loading after a
release — agrees. The comparison is `EngineFakeVersusRealR11Test` in the player module's `androidHostTest`.

## Testing your own engine

A custom `PlaybackEngine` has a contract that a fake cannot check (idempotent `release()`, no listener call after
`release()`, a cancelled `load` that leaves nothing behind, transport calls that tolerate the wrong state, constant
`supportedSpeedRange`). This library verifies its engines against one conformance suite, `PlaybackEngineContractTest`, an abstract class
in the player module's test sources whose clauses are the contract in the `PlaybackEngine` KDoc; an engine's test class
extends it and says how to build the engine (the scripted doubles do today, and the platform and desktop engines
are meant to). It lives in test sources and is not published, so copy the pattern: write one abstract clause set for your engine, build the subject per test, and override
the "nothing is loaded" check with a real handle check, because the default one proves only that the playhead is `0`,
which an engine that leaked its native handle also satisfies.

## What is not covered by these tests

`FakePlaybackEngine` substitutes the platform, so nothing below it is exercised: `MediaPlayer`'s,
`AVPlayer`'s, JavaFX's and VLC's own behavior, asset resolution inside a bundle or on the classpath, cleartext-HTTP
policy, audio-session category effects, codec support. Those need a device, a simulator or a desktop with the runtime installed, and no fake can stand in for
them — [`05-platform-notes.md`](05-platform-notes.md) lists what each platform actually does.

The module's own tests take the same split: the state machine, the release contract, clamping and
cancellation are covered in `commonTest`, including stress runs on real threads. `androidHostTest`
(Robolectric, test scope only) drives the Android engine against `ShadowMediaPlayer` to check that a
load cancelled mid-preparation releases its `MediaPlayer`; the engines are otherwise thin enough to be
verified by reading them against that document.

## Live playback

`FakeLiveAudioPlayer(config)` is the real live player over a `ScriptedLiveOutput`: the test writes audio, then asks
for what the speaker would with `fake.output.pull(frames)`, and can simulate a route change, an interruption or a
failure on `fake.output`.

