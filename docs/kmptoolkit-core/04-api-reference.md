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

## `AudioModeOwner`, `CommunicationDeviceOwner` (Android only)

Package `io.github.jamal_wia.kmptoolkit.core.audio`. `AudioManager.mode` and the communication device are one setting per
process, so each has one reference-counted owner.

```kotlin
@ToolkitInternalApi public interface AudioModeOwner { public fun acquire(mode: Int): AudioModeHold }
@ToolkitInternalApi public interface AudioModeHold { public fun release() }
@ToolkitInternalApi public fun sharedAudioModeOwner(context: Context): AudioModeOwner

@ToolkitInternalApi public interface CommunicationDeviceOwner {
    public fun request(device: AudioDeviceInfo): CommunicationDeviceHold
}
@ToolkitInternalApi public interface CommunicationDeviceHold { public fun release() }
@ToolkitInternalApi public enum class CommunicationDeviceRefusal { UNSUPPORTED, REFUSED, FAILED }
@ToolkitInternalApi public class CommunicationDeviceRefusedException : RuntimeException { val reason: CommunicationDeviceRefusal }
@ToolkitInternalApi public fun sharedCommunicationDeviceOwner(context: Context): CommunicationDeviceOwner
```

| Behaviour | Contract |
|---|---|
| Snapshot and restore (mode) | The first live hold remembers the mode it found; the last release sets it back. |
| Nested holds | The newest live hold's mode or device is in force; releasing it returns to the previous one. |
| Foreign change | A mode or device that somebody else set meanwhile is left alone on release. For the device, a different device only counts once ours was seen in force and is still available; a disconnected device is not a foreign change. |
| Device restore | The last release calls `clearCommunicationDevice()`, which removes only this process's request. |
| Below API 31 | `request` throws `UNSUPPORTED`; Bluetooth SCO there is the caller's job. |
| Refusal | A refused or failing request throws and counts nothing. |
| `release()` | Idempotent. Safe from any thread. |

The library declares no permission. Both calls need `MODIFY_AUDIO_SETTINGS` in the app's manifest to have an effect.

