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
| Restore (mode) | The last live hold's release writes the mode the first hold found, if it was `MODE_NORMAL` or `MODE_IN_COMMUNICATION`, and `MODE_NORMAL` otherwise. A read that still shows the previous round's mode (the platform applies writes late) counts as what that round restored. |
| Nested holds | The newest live hold's mode or device is in force; releasing it returns to the previous one. |
| Foreign change | The last release withdraws this process's requests anyway (clears the device, restores the mode): a request left behind would come back into force later. An earlier release does not overwrite a mode or device somebody else set. |
| Device restore | The last release calls `clearCommunicationDevice()`, which removes only this process's request. No earlier device is requested again, so a choice the same app made before the first hold is withdrawn. |
| Same process | The request slot is per process. A component of the app that sets the mode or device itself while a suite hold lives must go through the owner, or set it again after the release. |
| Below API 31 | `request` throws `UNSUPPORTED`; Bluetooth SCO there is the caller's job. |
| Refusal | A refused or failing request throws and counts nothing. |
| `release()` | Idempotent. Safe from any thread. |

The library declares no permission. Both calls need `MODIFY_AUDIO_SETTINGS` in the app's manifest to have an effect.

## `DesktopAudioHost` (`jvm` only)

Package `io.github.jamal_wia.kmptoolkit.core.audio`, all `@ToolkitInternalApi`. `desktopAudioHost(preferNative)` returns
the process's host, the same instance for the same choice.

```kotlin
public fun desktopAudioHost(preferNative: Boolean): DesktopAudioHost

public interface DesktopAudioHost {
    val runtime: DesktopAudioRuntime          // JAVA_SOUND_ONLY, NATIVE_MACOS, NATIVE_WINDOWS, NATIVE_LINUX
    val nativeFailure: Throwable?             // why a preferred native host could not load
    val devices: StateFlow<List<DesktopDevice>>
    fun voiceFeatures(deviceId: String?): Set<DesktopVoiceFeature>
    fun permission(): DesktopPermission
    suspend fun requestPermission(): DesktopPermission
    fun deviceAudioSupport(target: DesktopDeviceAudioTarget): DesktopDeviceAudioSupport
    fun openCapture(request: DesktopStreamRequest, sink: DesktopCaptureSink): DesktopCaptureStream
    fun openRender(request: DesktopStreamRequest, source: DesktopRenderSource): DesktopRenderStream
    fun openDeviceAudio(target: DesktopDeviceAudioTarget, request: DesktopStreamRequest,
                        sink: DesktopCaptureSink): DesktopCaptureStream
    fun createAacWriter(path: String, sampleRate: Int, channelCount: Int, bitRate: Int? = null): DesktopAacWriter
}
public interface NativeAudioHostProvider { fun create(osName: String): DesktopAudioHost? }
```

| Behaviour | Contract |
|---|---|
| Runtime gate | With `preferNative` on JDK 22+, the class `core.audio.ffm.NativeAudioHosts` is loaded by name; on older JDKs it is never asked for. macOS and Windows have native hosts; on Linux the answer is the Java Sound host. A load failure falls back too and is kept in `nativeFailure`. |
| Failures | `DesktopAudioException` with a `DesktopAudioError` and, when the system gave one, its `platformCode`; a Java Sound host answers `openDeviceAudio` with `UNSUPPORTED_RUNTIME`. |
| Formats | Samples cross the seam as interleaved `Float`. A `FLOAT32` request falls back to 16-bit when the device has no float line; `DesktopStream.format` says which. |
| Threads | Each running stream has its own daemon thread. After `stop()` returns, no callback runs, unless `stop()` was called from that callback. Callbacks run on normal, never real-time, threads and one at a time per stream. |
| Devices | `DesktopDevice` has `id`, `name`, directions, `kind`, the default flags, `sampleRates` and `maxChannelCount`. A native host gives ids that survive replugging; a Java Sound id is the mixer name, numbered when shared, and it tells no kind, default, rates or channels. |
| Loss | A stream that moves nothing for four seconds, or whose named device left the list, ends with `DEVICE_LOST`. `DesktopStallWatch` is that check, for every host to share. |
| Playback position | `DesktopRenderStream.playedFrames` counts, of the frames the source was asked for since open, those that left the device queue (played or flushed); `latencyFrames` is what lies between that and the ear, 0 where untold. |
| Capture time | `captureTimeNanos` is in the `System.nanoTime` domain; `null` on Java Sound. |
| Host-side changes | A host that follows the default device itself reports `onRouteChanged` and `onRestarted` on the sink or source. |
| Voice processing | `DesktopStreamRequest.voice` asks for features `voiceFeatures` names; `DesktopCaptureStream.applied` reads them back. A playback request with a non-empty set marks a two-way conversation. Java Sound offers none. |
| Permission, device audio | Answered without opening. Java Sound: `UNKNOWN` and `UNSUPPORTED_RUNTIME`. |
| Stop and resume | A playback `stop()` keeps the queued sound, `flush()` discards it. A capture restart drops what arrived while stopped. |
| Lost device | A line that keeps returning nothing (about two seconds of empty transfers), or that throws, ends the stream with `onError`. |
| Devices | Java Sound has no device events: the list is read every 2 s, only while `devices` is collected. `value` is the last read. An id is the mixer name, numbered when two devices share it. |

Java Sound gives no capture timestamps and no lost-frame counts: `captureTimeNanos` is `null`, `platformGapFrames` is 0.

The macOS host (JDK 22+, `ffm`):

| Behaviour | Contract |
|---|---|
| Capture rate | A plain capture runs at the device's own sample rate and, when the device has fewer, its channel count; `format` says which. Playback and voice processing take the format asked for. |
| Devices | Ids are CoreAudio device UIDs. `value` is read from the system on every access; collectors get changes, looked for every 2 s. A default stream is moved to a new default within a second (`onRouteChanged`); a capture whose new default has another format ends with `DEVICE_LOST`. |
| Voice processing | The voice-processing unit: echo cancellation and noise suppression come only together, gain control is separate. A playback stream is not paired with it. |
| Device audio | A process tap (macOS 14.2+), interleaved float in the tap's own format. A refused "System Audio Recording" permission delivers zeros. |
| Permission | Read from `AVCaptureDevice`. `requestPermission()` needs `NSMicrophoneUsageDescription` in the responsible application, or macOS ends the process. |
| AAC | `createAacWriter` writes `.m4a` through `ExtAudioFile`. |

The Windows host (JDK 22+, `ffm`, WASAPI in shared mode, Windows 10 and newer):

| Behaviour | Contract |
|---|---|
| Capture format | A plain capture runs at the device's mix rate (usually 48 kHz) and, when the device has fewer, its channel count; `format` says which. Playback takes the format asked for. Samples are float. |
| Devices | Ids are MMDevice endpoint ids. `value` is read from the system on every access; collectors get changes, looked for every 2 s. A default stream is moved to a new default within a second, or at once when its device is invalidated (`onRouteChanged`). The stream keeps its format on the new device (the system converts), for a capture and a system loopback alike; it ends with `DEVICE_LOST` only when the new device cannot be opened or the system cannot say which it is. |
| Voice processing | The Voice Capture DSP: echo cancellation, noise suppression and gain control, chosen separately, on a mono capture at 8000, 11025, 16000 or 22050 Hz (another asked rate gives 16000). With echo cancellation a silent playback runs on the default output and follows it, restarting the DSP; rounds in which the DSP has no output to listen to give no sound, and after 4 s without sound the capture ends with `DEVICE_LOST`. The microphone is held from `start` to `stop` only. Blocks of a processed capture carry no capture time and no count of lost frames. A playback stream is not paired with it. No voice isolation. |
| Device audio | `WholeSystem` is a loopback of an output device (a named one with `deviceId`), kept running by a silent playback. `OwnProcess` and `OtherProcess` capture a process and its children from build 20348 (`OS_VERSION_TOO_OLD` below), at the default output's mix rate. One process without its children (`includeChildren = false`) is `PLATFORM_CANNOT`. `WholeSystem` includes this app's own output. |
| Permission | Read from the privacy switches in the registry: `DENIED` when one says so, `GRANTED` when the user's says "Allow", else `UNKNOWN`. Windows shows no prompt. |
| AAC | `createAacWriter` writes `.m4a` through the Media Foundation sink writer: 44100 or 48000 Hz, one or two channels, the offered bit rate (96 to 192 kbit/s) nearest to the asked one. An edition without the media features answers `UNSUPPORTED_RUNTIME`. |

