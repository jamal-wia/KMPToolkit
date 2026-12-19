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

## `Unsupported`, `UnsupportedCode` (package `...core.audio`)

Why an audio operation cannot be done, shared by the recorder and the live player: `Unsupported(code,
minimumPlatformVersion)` with `UnsupportedCode` one of `PLATFORM_CANNOT`, `OS_VERSION_TOO_OLD`,
`UNSUPPORTED_RUNTIME`, `HARDWARE_ABSENT`, `COMBINATION_NOT_OFFERED`, `NOT_PERMITTED_BY_SOURCE_APP`,
`OPTIONAL_MODULE_MISSING`.

## `AppAudioBus` (iOS only, package `...core.audio`)

```kotlin
public object AppAudioBus {
    public fun subscribe(listener: AppAudioListener): () -> Unit
    public fun follow(item: AVPlayerItem): () -> Unit
}
public fun interface AppAudioListener { public fun onAudio(source: Any, audio: AppAudioFrames) }
public class AppAudioFrames(samples: FloatArray, frames: Int, sampleRate: Int, channelCount: Int)
```

The players call `follow` for every item, on the main thread. While somebody is subscribed, the item carries an
`MTAudioProcessingTap` that passes the audio on unchanged and hands a copy to the listeners, on the system's audio
threads. A streamed (HLS) item has no track to tap.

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

## `EndOfPlaybackArbiter` (iOS only, package `...core`)

```kotlin
public interface EndOfPlaybackPort<S : Any> {
    public val durationMs: Long               // 0 when unknown
    public val clockMs: Long
    public val pendingTargetMs: Long?         // the latest seek accepted and not completed
    public val wantsToPlay: Boolean
    public val isLooping: Boolean
    public fun isPending(seek: S): Boolean
    public fun targetMsOf(seek: S): Long
    public fun seekToStart(): S
    public fun resumeIfPlaying()
    public fun runBehindQueued(block: () -> Unit)
    public fun refresh()
    public fun reportCompletion()
}

public class EndOfPlaybackArbiter<S : Any>(port: EndOfPlaybackPort<S>) {
    public fun seek(seek: S, apply: () -> Unit)
    public fun start(): Boolean
    public fun playedToEnd()
}
```

Both are `@ToolkitInternalApi`. One arbiter per loaded source, every call and every port member on the main thread
(`pendingTargetMs` reflects seeks accepted on any thread).

| Behaviour | Contract |
|---|---|
| `seek` | Calls `apply` to hand the seek to the player. A seek away from a reached, unreported end supersedes that end and resumes a playing source. |
| `start` | `true` when served by a looping restart, because the latest seek rests on the end of a looping source; otherwise the engine plays. |
| `playedToEnd` | A superseded end is neither reported nor restarted. Otherwise a looping source restarts, and any other source is refreshed and reports completion. |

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
| Device restore | The device in force before the first request is remembered. The last release withdraws this process's request; it then requests that earlier device again when it is an external one (wired, USB, Bluetooth, BLE, hearing aid), still available, and nobody routed elsewhere meanwhile (no foreign change). A built-in device (earpiece, speaker) or none is cleared with `clearCommunicationDevice()`, so the system routes by itself. If the platform refuses the earlier device, the request is cleared. |
| Same process | The request slot is per process. A component of the app that sets the mode or device itself while a suite hold lives must go through the owner, or set it again after the release. |
| Below API 31 | `request` throws `UNSUPPORTED`; Bluetooth SCO there is the caller's job. `CommunicationRouteOwner` writes the global speakerphone (and SCO) switch instead, while a wish is live, the communication mode is held and no headset is connected; it puts it back at the last withdrawal only. A process that dies before that leaves the switch as written. |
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
| Runtime gate | With `preferNative` on JDK 22+, the class `core.audio.ffm.NativeAudioHosts` is loaded by name; on older JDKs it is never asked for. macOS, Windows and Linux have native hosts. A load failure (on Linux also: no `libpulse.so.0` or no sound server) falls back too and is kept in `nativeFailure`. |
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
| Capture rate | A plain capture and a process tap run at the device's own rate and are converted to the rate asked for by `AudioConverter`; `deviceSampleRate` tells the device's. A rate it cannot convert to is `UNSUPPORTED_FORMAT`. A device with fewer channels than asked delivers its own count; `format` says which. Playback and voice processing take the format asked for. |
| Devices | Ids are CoreAudio device UIDs. `value` is read from the system on every access; collectors get changes, looked for every 2 s. A default stream is moved to a new default within a second (`onRouteChanged`); a capture whose new default has another format ends with `DEVICE_LOST`. |
| Voice processing | The voice-processing unit: echo cancellation and noise suppression come only together, and gain control only with them (`offersVoiceCombination`). While a voice capture runs, the voice-communication playback (the first of each) is played by the same unit, which is what it cancels; otherwise the playback has a unit of its own. Other applications are ducked as little as the system allows. |
| Device audio | A process tap (macOS 14.2+), interleaved float in the tap's own format. A refused "System Audio Recording" permission delivers zeros. |
| Permission | Read from `AVCaptureDevice`. `requestPermission()` needs `NSMicrophoneUsageDescription` in the responsible application, or macOS ends the process. A packaged `.app` without the key is answered `DENIED` and nothing is asked; opening a capture or a tap (`NSAudioCaptureUsageDescription`) without its key fails with `PERMISSION_DENIED`. |
| AAC | `createAacWriter` writes `.m4a` through `ExtAudioFile`. |

The Windows host (JDK 22+, `ffm`, WASAPI in shared mode, Windows 10 and newer):

| Behaviour | Contract |
|---|---|
| Capture format | A plain capture runs at the requested rate, which the system converts to from the device's mix rate (`deviceSampleRate`), and at the requested channel count, or the device's when that has fewer; `format` says which. Playback takes the format asked for. Samples are float. |
| Devices | Ids are MMDevice endpoint ids. `value` is read from the system on every access; collectors get changes, looked for every 2 s. A default stream is moved to a new default within a second, or at once when its device is invalidated (`onRouteChanged`). The stream keeps its format on the new device (the system converts), for a capture and a system loopback alike. A stream whose device is invalidated but still there (its format or enhancements changed, the driver or the audio service restarted, the machine woke up), default or named, is opened on the same device again, trying for about 5 s also while the system knows the device but it is not active (a driver reload, resume from sleep); a default stream takes a different default at once when its own device is active or forgotten, and otherwise only after 2 s. It then reports `onRestarted` with the missing frames where the capture times tell them (no `onRouteChanged`). It ends with `DEVICE_LOST` when the device is gone with no other default, cannot be opened again, or the system cannot say which it is. |
| Voice processing | The Voice Capture DSP: echo cancellation, noise suppression and gain control, chosen separately, on a mono capture at 8000, 11025, 16000 or 22050 Hz (another asked rate gives 16000). With echo cancellation a silent playback runs on the default output and follows it, restarting the DSP, and the DSP is told to listen to that same output; its devices are looked up again before every start, and a microphone that is gone by then is `DEVICE_LOST`; rounds in which the DSP has no output to listen to give no sound, and after 4 s without sound the capture ends with `DEVICE_LOST`. The microphone is held from `start` to `stop` only. Blocks of a processed capture carry no capture time and no count of lost frames. A playback stream is not paired with it. A conversation (a request with voice processing, on a capture or a playback) takes and follows the default devices for calls (`eCommunications`), and says which with `onRouteChanged` where the plain default is another one. The DSP is drained every 10 ms. No voice isolation. |
| Ducking | Every stream that is not part of a conversation (a voice capture or a `VoiceCommunication` render) calls `SetDuckingPreference(TRUE)` on its audio session, the process's default one on that device. |
| Processing | A microphone opened without voice processing is asked for raw (`AUDCLNT_STREAMOPTIONS_RAW`) where the device says it can: `applied` then reads noise suppression, echo cancellation and gain control off. Where it cannot, or refuses, the driver's and Windows' own effects may run and `applied` says nothing. |
| Device audio | `WholeSystem` is a loopback of an output device (a named one with `deviceId`), kept running by a silent playback. `OwnProcess` and `OtherProcess` capture a process and its children at the requested rate: supported from build 20348; on 19041 to 20347 (Windows 10 2004 and later) support is `UNKNOWN` (with `minimumOsVersion` 10.0.20348) and opening is tried: `E_NOTIMPL` and `REGDB_E_CLASSNOTREG` are `UNSUPPORTED_RUNTIME`, which the recorder reports as `OS_VERSION_TOO_OLD`, any other failure keeps its own error; below, `OS_VERSION_TOO_OLD`. One process without its children (`includeChildren = false`) is `PLATFORM_CANNOT`. `WholeSystem` includes this app's own output. A process that plays nothing is given nothing by Windows: the time it is silent is handed over as zeros (up to 200 ms behind), so positions stay true to the clock; `OwnProcess` also keeps a silent playback of its own running. |
| Permission | Read from the privacy switches in the registry: `DENIED` when one says so, `GRANTED` when the user's says "Allow", else `UNKNOWN`. Windows shows no prompt. |
| AAC | `createAacWriter` writes `.m4a` through the Media Foundation sink writer: 44100 or 48000 Hz, one or two channels, the offered bit rate (96 to 192 kbit/s) nearest to the asked one. `aacAvailable()` says whether Media Foundation and an AAC encoder are there (editions without the media features have none; `createAacWriter` answers `UNSUPPORTED_RUNTIME` there). |

The Linux host (JDK 22+, `ffm`, over `libpulse`; PipeWire serves the same protocol):

| Behaviour | Contract |
|---|---|
| Server | The host is created only when a PulseAudio server answers; it is never started by the library. |
| Formats | 32-bit float at the rate and channel count asked for: the server converts. |
| Devices | Sources are inputs and sinks outputs, ids are their PulseAudio names. Monitor sources are not listed. The server is asked every 2 s on a connection the queries share; `value` answers from the last answer without a round-trip, and a query that fails keeps the list. |
| Following defaults | A stream on the default device is moved by the server, which `onRouteChanged` reports. A stream opened on a named device never moves and ends with `DEVICE_LOST` when the device goes, within about three seconds where the server would keep it running (PipeWire). |
| Device audio | `WholeSystem` records the monitor of the default sink and follows it within about three seconds, reporting what was missed as `platformGapFrames`. An output that sends nothing while idle does not end the stream; the silent time is reported the same way when sound returns. Own or other process: `PLATFORM_CANNOT` (`openDeviceAudio` fails with `FAILED`). |
| Processing, permission, AAC | None: no voice processing, `UNKNOWN` permission, no AAC encoder. |
| Bindings | 64-bit little-endian processes only; anything else falls back to Java Sound. |
| Capture time | The clock at the read minus the latency the server tells; `null` until it tells one. Holes the server reports are `platformGapFrames`. |
| Playback position | `playedFrames` is what was written minus the server's latency; `latencyFrames` is 0. |

