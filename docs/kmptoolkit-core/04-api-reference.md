# kmptoolkit-core — API reference

Every symbol here is `@ToolkitInternalApi`: public because Kotlin has no visibility between "same
module" and "everyone", **not** part of the compatibility promise — except `@ToolkitInheritanceApi`,
which is public API. Package `io.github.jamal_wia.kmptoolkit.core`; targets Android, iOS, `jvm`.

## `@ToolkitInheritanceApi`

```kotlin
@RequiresOptIn(level = RequiresOptIn.Level.ERROR, message = "Implemented by KMPToolkit only: ...")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS)
public annotation class ToolkitInheritanceApi
```

*Since 7.0.0. Public API, not `@ToolkitInternalApi`.* Marks, through `@SubclassOptInRequired`, a
public interface that only KMPToolkit implements: `AudioPlayer`, `VideoPlayer` and
`VideoControlsScope`. Using such a type needs nothing. Implementing one outside the library is a
compile error unless the implementing class opts in with `@OptIn(ToolkitInheritanceApi::class)`,
which accepts that a new abstract member in any release may break it.

For a test double, do not implement the interface: build the real player over the module's
scriptable engine — `createAudioPlayer(FakePlaybackEngine())` or
`createVideoPlayer(FakeVideoPlaybackEngine())`.

Before 7.0.0 the marker was `io.github.jamal_wia.kmptoolkit.video.player.ToolkitInheritanceApi`
in `kmptoolkit-video-player`; a consumer that opted in changes that one import.

## `@ToolkitInternalApi`

```kotlin
@RequiresOptIn(level = RequiresOptIn.Level.ERROR, message = "Cross-module internal API — not part of the public contract.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
public annotation class ToolkitInternalApi
```

Marks API shared between `kmptoolkit-*` modules. May change in any release without a major-version
bump. It was declared in `kmptoolkit-video-player` before 2.2.0; the import is now
`io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi`.

## `StateMachineLock`

```kotlin
@ToolkitInternalApi
public class StateMachineLock {
    public fun <T> exclusive(block: () -> T): T
    public fun submit(action: () -> Unit)
}
```

Serializes every transition of a state machine, whichever thread it arrives on.

| Member | Blocks? | Contract |
|---|---|---|
| `exclusive(block)` | Yes, until the lock is free | Runs `block` holding the lock and returns its value. Reentrant on the same thread. When the outermost section ends, runs whatever was queued meanwhile, before returning. |
| `submit(action)` | Never | Runs `action` now if the lock is free; otherwise queues it for the thread holding the lock, which runs it before letting go. |

Details that tests pin down:

- **Order.** Queued actions run in the order they were queued, including actions queued by a queued
  action (those go to the back).
- **Same-thread submit.** An action submitted from inside an `exclusive` section on the same thread
  is queued, and runs after the section's block, before the outermost `exclusive` returns.
- **Failure.** When a queued action throws, the ones behind it still run. The first failure is then
  rethrown by the call that drained the queue (the outermost `exclusive`, or `submit` when the lock
  was free); later failures are attached to it as suppressed exceptions. When the block of
  `exclusive` itself throws and no queued action fails, the block's exception propagates and the
  queue is still drained.
- **No deadlock with engine locks.** An engine usually reports events while holding a lock of its
  own, and a transition holds this lock while calling into the engine. Because `submit` never waits
  for this lock, those two locks can never be taken in opposite orders and wait on each other.

## `ReentrantLockHandle` and `newReentrantLock()`

```kotlin
@ToolkitInternalApi
public interface ReentrantLockHandle {
    public fun lock()
    public fun unlock()
    public fun tryLock(): Boolean
}

@ToolkitInternalApi
public expect fun newReentrantLock(): ReentrantLockHandle
```

A plain reentrant lock: `java.util.concurrent.locks.ReentrantLock` on Android and `jvm`,
`NSRecursiveLock` on iOS. The building block of `StateMachineLock`; exposed only because it is
`expect`/`actual` public.

## `SharedIdleTimer`, `IdleTimerHolder`, `IdleTimerHold` (iOS only)

```kotlin
@ToolkitInternalApi
public interface IdleTimerHolder {
    public fun acquire(): IdleTimerHold
}

@ToolkitInternalApi
public interface IdleTimerHold {
    public fun release()
}

@ToolkitInternalApi
public val SharedIdleTimer: IdleTimerHolder

@ToolkitInternalApi
public fun newIdleTimerHolder(
    readFlag: () -> Boolean,
    writeFlag: (Boolean) -> Unit,
    isMainThread: () -> Boolean,
    postToMain: (() -> Unit) -> Unit,
): IdleTimerHolder
```

Reference-counted holds on `UIApplication.idleTimerDisabled`, one switch for the whole process.
`SharedIdleTimer` is the one instance over the real flag. Every module in the suite that keeps the
screen on uses it: the system-bars `ScreenWakeLockController` and the video surface.

| Member | Contract |
|---|---|
| `acquire()` | Takes a hold. The timer is disabled while at least one hold is live. Safe from any thread. |
| `IdleTimerHold.release()` | Gives that hold back. Idempotent, so a double release cannot release someone else's hold. |
| `newIdleTimerHolder(...)` | A holder over a fake flag and a fake main queue, for the tests of the modules that share `SharedIdleTimer`. A unit-test binary has no `UIApplication`. |

Details that tests pin down:

- **Save and restore.** The first hold saves the flag's current value, and the last release
  restores it. An app that disabled the timer itself keeps it disabled.
- **Main thread.** The flag is written only on the main thread. Called anywhere else, the write is
  posted to the main queue.
- **Last call wins.** The count changes atomically, at the call. Each main-thread write applies the
  count as it is when the write runs. A change queued from a background thread therefore never
  overrides a later one made on the main thread.

## `SharedAudioSession` (iOS only, package `...core.audio`)

```kotlin
public val SharedAudioSession: AudioSessionCoordinator
public fun newAudioSessionCoordinator(control: AudioSessionControl, notificationCenter: NSNotificationCenter = ...): AudioSessionCoordinator

public interface AudioSessionCoordinator {
    public fun acquire(need: AudioSessionNeed): AudioSessionHold
    public val events: Flow<AudioSessionEvent>
}
public interface AudioSessionHold {
    public fun release()
    public fun reactivate()
    public fun setPreferredInput(port: String?)
}
public class AudioSessionNeed(input: Boolean, mode: AudioSessionMode, options: AudioSessionOptions = ..., owner: String)
```

Reference-counted holds on the process-wide `AVAudioSession`. All `@ToolkitInternalApi`, as are the types they use
(`AudioSessionMode`, `AudioSessionCategory`, `AudioSessionOptions`, `AudioSessionRefusedException`,
`AudioSessionEvent`, `SessionSnapshot`, `AudioSessionControl`).

| Rule | Contract |
|---|---|
| Category | `PlayAndRecord` while any input hold lives, otherwise `Playback`. |
| Mode | The most recent input hold's; with no input hold, the most recent playback hold's. |
| Options | Bluetooth HFP and high-quality recording (iOS 26) from the input hold; A2DP, default-to-speaker and mix-with-others are the OR over the live holds. In `Playback` only mix-with-others applies. |
| Applying | `setCategory` only when the configuration changes or is unknown (first use, after the last release, after a media-services reset). The session is activated on every `acquire`. |
| Single input | A second input hold is refused (`SET_CATEGORY`, domain `kmptoolkit`, code 1) and not counted. |
| Restore | The category, mode and options found before the first hold are put back at the last release. |
| Deactivation | Only when the hold released last is an input hold. |
| Refusal | `acquire` throws `AudioSessionRefusedException` and counts nothing; `release` never throws. |
| Preferred input | Set by port UID on a hold; cleared when that hold is released. |
| Reactivation | `reactivate` applies the merged configuration if changed or unknown, activates, and sets the hold's preferred input again; no new epoch. A refusal throws and keeps the hold; a `PREFERRED_INPUT` refusal means the session is active and the preference was dropped. |
| Events | Interruption began and ended, route change (with the port UIDs of the previous inputs), media-services reset, observed for any sender. No replay: subscribe before `acquire` (`launch(start = CoroutineStart.UNDISPATCHED)` or `onSubscription`). |

```kotlin
public class AudioSessionHoldSlot(coordinator: AudioSessionCoordinator) {
    public fun adopt(owner: Any)
    public fun acquire(need: AudioSessionNeed, owner: Any)
    public fun release(owner: Any)
    public fun releaseAll()
}
```

The one hold of an object that loads one source after another (the players). A load takes over the hold of the
one before with `adopt`, replaces it with `acquire` (new hold first, then the old one is released) and gives back
what it still owns with `release` if it fails. Owners are compared by identity.

## `SharedAudioEngine` (iOS only, package `...core.audio`)

```kotlin
public val SharedAudioEngine: AudioEngineHost
public fun newAudioEngineHost(port: AudioEnginePort): AudioEngineHost

public interface AudioEngineHost { public fun attach(client: AudioEngineClient): AudioEngineLease }
public interface AudioEngineLease {
    public fun start()
    public fun stop()
    public fun release()
}
```

One `AVAudioEngine` for the process, used only on one private serial queue. All `@ToolkitInternalApi`, as are
`AudioEngineClient`, `AudioEngineClientKind`, `AudioEngineInstance`, `AudioEnginePort`, `AudioEngineException` and
`AudioEngineResetException`.

| Behaviour | Contract |
|---|---|
| Lifetime | Created by the first `attach`, stopped and dropped by the last `release`. |
| Running | While at least one lease has `start`ed and not `stop`ped. |
| Clients | `INPUT` (one at a time), `PLAYER`, `MONITOR`. `onAttach`, `onDetach`, `onConfigurationChange` and `onEngineFailed` run on the engine queue and may call their lease. |
| Voice processing | On while an input client is attached and it or a player client asks for it (a player alone never opens the microphone); switched only with the engine stopped. Every other client then gets `onConfigurationChange` before the restart. |
| Attach failure | `onDetach` is not called; the client removes what it added before throwing. |
| Session holds | Every client holds its own `AudioSessionHold` while its lease may run, and stops or releases the lease before the hold. |
| Media-services reset | The engine is dropped, every client gets `onEngineFailed(AudioEngineResetException)` once, its lease is dead, and the next `attach` creates a new engine. |
| Configuration change | Every client is told once, then the engine is restarted if needed; a failure goes to `onEngineFailed`. |
