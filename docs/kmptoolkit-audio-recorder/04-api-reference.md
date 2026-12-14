# kmptoolkit-audio-recorder — API reference

> **8.0.0 (unreleased).** The recorder API was replaced. What follows still describes 7.0.0 and will be rewritten
> before the release; until then the KDoc of `AudioRecorder`, `RecordingRequest` and `RecorderState` is the
> reference, and the changes are listed under `[Unreleased]` in `CHANGELOG.md`.

Every public symbol in `io.github.jamal_wia.kmptoolkit.audio.recorder`, its contract, and its
thread-safety.

## Factories

```kotlin
// androidMain
public fun createAudioRecorder(
    context: Context,
    config: AudioRecorderConfig = AudioRecorderConfig(),
    coroutineContext: CoroutineContext = Dispatchers.Default,
): AudioRecorder

// iosMain
public fun createAudioRecorder(
    config: AudioRecorderConfig = AudioRecorderConfig(),
    coroutineContext: CoroutineContext = Dispatchers.Default,
    managesAudioSession: Boolean = true,
): AudioRecorder
```

iOS `managesAudioSession`: `true` holds the shared `AVAudioSession` for recording from `prepare` until release
(one recorder of the process at a time); `false` never touches it and fails `prepare` unless the category is
`PlayAndRecord` or `Record`. See [`05-platform-notes.md`](05-platform-notes.md#ios).

Returns a recorder backed by `MediaRecorder` / `AVAudioRecorder`. The factory is per-platform rather
than `expect`/`actual` because only Android needs a `Context`; construct it in your platform layer
and pass the common `AudioRecorder` upwards.

Only `context.applicationContext` is retained, so passing an Activity cannot leak it. `config` is
fixed for the recorder's lifetime — the platform applies encoder settings at prepare time, so
changing them means a new recorder.

`coroutineContext` is the single place the module decides what runs where: the `elapsed` ticker's
and `level` meter's scope, and the `withContext` behind `prepare`/`stop`/`cancel` that keeps their
filesystem and encoder work off the caller's thread. The platform engines deliberately choose no
dispatcher of their own, so this parameter really does control all of it. A `Job` in it is ignored:
the recorder runs under a job of its own, so `release()` never cancels a job that belongs to you
(`viewModelScope.coroutineContext` is safe to pass). It mirrors
`kmptoolkit-audio-player`'s factories, so a consumer that pins one module's background work pins the
other identically.

The returned instance holds no native resource until the first successful `prepare()`, and holds
one until `release()`.

```kotlin
// jvmMain (since 8.0.0): microphone capture through Java Sound; see Platform notes, Desktop
public fun createAudioRecorder(
    coroutineContext: CoroutineContext = Dispatchers.Default,
    backend: DesktopAudioBackend = DesktopAudioBackend.Auto,
): AudioRecorder
public fun createAudioInputs(backend: DesktopAudioBackend = DesktopAudioBackend.Auto): AudioInputs
public enum class DesktopAudioBackend { Auto, Native, JavaSound }
```

## `AudioRecorder`

```kotlin
public interface AudioRecorder {
    public val state: StateFlow<RecorderState>
    public val elapsed: StateFlow<Duration>
    public val level: StateFlow<Float> // since 1.9.0
    public val levelSamples: Flow<Float> // since 1.9.0

    public suspend fun prepare(outputPath: String? = null): RecorderResult<String>
    public fun start(): RecorderResult<Unit>
    public fun pause(): RecorderResult<Unit>
    public fun resume(): RecorderResult<Unit>
    public suspend fun stop(): RecorderResult<RecordedFile>
    public suspend fun cancel(): RecorderResult<Unit>
    public fun release()
}
```

**Which operations suspend:** *an operation that can touch the filesystem suspends; an operation
that only moves recorder state does not.* `prepare` creates the directory and opens the file, `stop`
finalizes the container, `cancel` deletes the partial file — those three suspend, and run their I/O
on the factory's `coroutineContext`. `start`, `pause`, and `resume` are flips of the native
recorder's own state and do not. `release` is the documented exception; see below.

**Thread-safety:** the six operations plus `release` are **not** safe to call from several threads
at once and must be called from one thread. `state`, `elapsed`, and `level` are `StateFlow`s and
`levelSamples` is a `Flow`; all of them are safe to collect from any thread. System events arrive on
platform threads and are serialized with your calls internally: every transition runs under one
lock, and slow work — finalizing a long file — runs off it. A call of yours that arrives while such a
finalization is in flight does not block a thread and does not touch the engine, but it is not
instant either: `prepare`, `stop` and `cancel` **suspend** until the finalization lands and then
decide again against the state it published; `start`, `pause` and `resume` do not wait and return
`IllegalState` carrying the state that is still published (`Ready`, `Recording` or `Paused`). So
`IllegalState` can come from a race with a system event, not only from a bug in your wiring.

### Transition table

| From \ Operation | `prepare` | `start` | `pause` | `resume` | `stop` | `cancel` |
|---|---|---|---|---|---|---|
| `Idle` | yes | no | no | no | no | no |
| `Preparing` | no | no | no | no | no | no |
| `Ready` | yes | yes | no | no | no | yes |
| `Recording` | no | no | yes | no | yes | yes |
| `Paused` | no | no | no | yes | yes | yes |
| `Completed` | yes | no | no | no | no | no |
| `Interrupted` | yes | no | no | no | yes² | yes³ |
| `Failed` | yes | no | no | no | no | yes¹ |
| `Released` | no | no | no | no | no | no |

¹ Only when `Failed.outputPath` is non-null; the file is deleted and the state becomes `Idle`. From
a `Failed` without a path `cancel` is illegal, as before.
² Returns the interrupted recording again as a success and leaves `state` unchanged — no emission,
not `Completed`.
³ Deletes the interrupted file, although it is finalized and playable, and the state becomes `Idle`:
`cancel` is the discard. To keep the file, do not call `cancel`; `prepare` starts a fresh recording
and never deletes it.

While the system's event is being finalized `state` still shows the old value (`Ready`, `Recording`
or `Paused`): `start`, `pause` and `resume` then return `IllegalState` with that state, and
`prepare`, `stop` and `cancel` wait for the outcome and then use the row of the state it
published. A `stop` that waited for a finalization that **failed** finds `Failed(RecordingLost)` and
returns `IllegalState` — the file it would have returned does not exist in a usable form; read the
state.

A "no" returns `RecorderResult.Failure(RecorderError.IllegalState(state, operation))` — or
`AlreadyReleased` from `Released` — and changes nothing. `release()` is legal everywhere and never
fails.

`prepare` from `Completed`, `Interrupted` or `Failed` starts a fresh recording; the previous file —
the caller's, in all three — is never deleted. Only a `Ready` file, which was never recorded into,
is discarded.

**System events.** From `Recording` or `Paused`, an event from the platform moves `state` to
`Interrupted` (the file was finalized) or to `Failed(RecordingLost)` (it was not); from `Ready` to
`Failed(RecordingLost)` with no path. Only the first event of a recording counts: the engine's listener is
detached when its finalization starts, and anything still queued behind it changes nothing, whatever
its reason. A `stop()` or `cancel()` that has already started wins: the event is ignored. A file that is no
longer a regular file when the encoder has finished (deleted, or replaced by a directory, meanwhile) is a file that
could not be finalized: the state is `Failed(RecordingLost)` with an `IllegalStateException` as `cause`, and the
path is kept, never an `Interrupted` that names it. See
[`03-guide.md`](03-guide.md#when-the-system-ends-a-recording) and
[`05-platform-notes.md`](05-platform-notes.md#when-the-system-ends-a-recording).

### `state: StateFlow<RecorderState>`

The lifecycle position. Starts at `Idle`. Emits only on transitions — never on a duration tick.
Changes as a result of an operation, or when the system ends a recording (to `Interrupted`, or to a
`Failed` carrying `RecordingLost`).

### `elapsed: StateFlow<Duration>`

Time recorded into the current file, for a timer. Advances only in `Recording`, republished every
`config.durationUpdateInterval` (only the `elapsed` cadence; the free-space watchdog keeps its own). Freezes on `pause`, continues on `resume`, holds the final duration
after `stop`, resets to `ZERO` on `prepare`, `cancel`, and `release`. When the system ends the
recording it freezes at the moment the event was observed and stays there while `state` is
`Interrupted`. For `MicrophoneSilenced` that moment is when the silencing began, which is up to the
debounce (about 400 ms) *earlier* than when it was reported: the ticker keeps publishing while the
silence is debounced, so `elapsed` steps **back** by up to the debounce when `Interrupted`
arrives. A timer that must never go backwards should clamp, or show `recording.duration` once the
state is `Interrupted`.

Wall-clock time between `start` and `stop`, not a measurement of the encoded file.

### `level: StateFlow<Float>`

*Since 1.9.0.* Peak loudness of the microphone input, normalised to `0f..1f`: `0f` at or below
`config.levelFloorDbfs`, `1f` at full scale (0 dBFS), linear in decibels between. A level meter, not
an amplitude, so quiet speech is visible.

Each value is the loudest sample since the previous one, published every
`config.levelUpdateInterval`. It is not smoothed.

Measured only while `state` is `Recording` **and** at least one collector of `level` or
`levelSamples` is subscribed; a recorder nobody meters does no metering work. `0f` in every other
state, and as soon as the last collector leaves. Reading `level.value` without collecting does not
start metering. Pause, stop, cancel, and release set it to `0f` immediately, and nothing is
published after `release()`. A `pause()` the platform refuses leaves the recorder `Recording`, so
metering continues.

Being a `StateFlow`, it conflates equal consecutive values: in silence it stays at `0f` and emits
nothing, and a clamped `1f` repeats the same way. That suits a pulsing indicator; for a waveform use
`levelSamples`.

The first value after metering starts (on `start`, `resume`, or the first collector arriving) comes
one interval later, not at once. How each platform produces the number is in
[`05-platform-notes.md`](05-platform-notes.md#input-level); a scripted stand-in for tests is
`FakeAudioRecorder.emitLevel`, in [`06-testing.md`](06-testing.md).

### `levelSamples: Flow<Float>`

*Since 1.9.0.* Every sample the level meter takes, on the same `0f..1f` scale as `level`, one per
`config.levelUpdateInterval` — repeats included, so silence keeps arriving as `0f` and a waveform
keeps moving while the user is quiet. Collect this to draw a waveform and `level` to draw a meter.

Hot and not replayed: a collector receives the samples taken after it subscribed. It emits only
while `state` is `Recording` (nothing while paused, so a waveform pauses with the recording), never
after `release()`, and it does not complete. A reading the platform could not provide produces no
sample. Collecting it starts metering exactly as collecting `level` does, and the two share one
meter: collecting both does not sample the microphone twice. A collector that falls more than 64
samples behind loses the oldest. The public type is `Flow<Float>`, not `SharedFlow`, so no replay
cache is part of the contract.

A `pause()` or `stop()` that lands while a sample is being taken can leave at most one extra sample
in the stream, a real reading taken a moment before the transition, since an emitted sample cannot
be taken back. `level` is repaired to `0f` in that window; the stream is not.

### `suspend fun prepare(outputPath: String? = null): RecorderResult<String>`

Opens the microphone and the output file. Returns the resolved absolute path.

Checks, in order — first failure ends the call and moves `state` to `Failed`:

| Check | Error on failure |
|---|---|
| not released | `AlreadyReleased(PREPARE)` |
| legal in current state | `IllegalState(state, PREPARE)` |
| `RECORD_AUDIO` granted | `PermissionDenied` |
| format encodable here | `UnsupportedFormat(format)` |
| an explicit `outputPath` is absolute and non-blank | `DirectoryNotWritable(path)` |
| output has a parent directory, creatable and writable | `DirectoryNotWritable(path)` |
| free space ≥ `config.minimumFreeSpaceBytes` | `InsufficientStorage(path, required, available)` |
| platform recorder prepares | `EngineFailure(PREPARE, cause)` |

`outputPath = null` generates `<directory>/<prefix>_<epochMillis>_<token>.<extension>` from
`config.storage`, where `<token>` is 32 random hex characters — unique even for two recorders
preparing in the same millisecond, or after the wall clock stepped backwards. Parent directories are created. An explicit `outputPath` must be absolute — a
blank or relative one is rejected before the filesystem is touched, because on iOS
`NSURL.fileURLWithPath("")` raises an Objective-C exception that Kotlin/Native cannot catch.

An unexpected throw from a platform call before the engine runs (an unresolvable app directory, a
filesystem error) is reported as `EngineFailure(PREPARE, cause)` too; `state` never stays at
`Preparing` after the call, so the recorder can prepare again.

**An existing file at an explicit `outputPath`** is replaced when preparation succeeds (the platform
truncates it). When preparation fails or is cancelled, a file that was already there is not deleted by
the library — only a file this call created is — though the platform may already have truncated it.

**Handing an explicit path from one recorder to the next.** A recorder never deletes a file it no
longer owns. Each `prepare()` claims its path in an in-process registry before it looks at the file,
and a later claim on the same path (the next screen's recorder) takes it over. The takeover becomes
final only when that `prepare()` succeeds, even if a still newer `prepare()` on the path is running at that
moment (engines finish in any order; the newer one then sits on top, and if it fails the path goes back to
the recorder that succeeded, never to one older than it). A later `prepare()` that fails or whose caller is cancelled
gives the path back, so the earlier recorder, if it is still prepared, interrupted or recording,
deletes its file on `release()`/`cancel()` as described here. If the earlier recorder is released or
cancelled while the later `prepare()` is still running, it leaves the file alone, and if that later
attempt then fails, the file stays. Two `prepare()` calls running at the same time on one explicit path are
not supported: the library guarantees only that an earlier recorder never deletes the recording of a later one
that succeeded. A successful `prepare()` keeps its claim for the whole session, and
every deletion of the session's file goes
through it: the late tail of a `prepare()` that was released while opening the file, the file removal
of a `cancel()` whose finalization is still running when the recorder is released, the cleanup after
the system ends a prepared recording, `release()` or a new `prepare()` on a recorder that is only
prepared, and a failed `start()`. If a newer recorder has taken the same explicit `outputPath` in the
meantime, the older recorder leaves the file alone, so a released recorder can never delete the newer
recorder's recording. The cost, in the narrow case where the old attempt's engine had already created
a zero-byte file when the new recorder started, is that this file is not cleaned up by the old
recorder (the new recorder's own recording replaces it). The claim ends when the file is deleted or
when the recorder is prepared again or released, so the registry holds at most one entry per live
recorder. It lives only inside one process; a path shared between processes, or reused by something
other than a recorder of this library, is not protected. Generated paths are unique and never meet
this case. Two spellings of one path count as the same path: repeated separators, `.` and `..`
segments and letter case are ignored. A file reached through a symbolic or hard link under a different
path is not recognised as the same.

Cancellable at every point, including while the directory and free-space checks are still pending:
on cancellation the native recorder is released, the file is deleted, `state` returns to `Idle`, and
`CancellationException` propagates. A worker context that refuses the work (an executor that was
shut down) is reported as `EngineFailure(PREPARE, cause)`, not as a cancellation of the caller.

Preparing from `Ready` deletes the previously prepared file that was never recorded into. Preparing
from `Completed` leaves the finished file alone.

### `fun start(): RecorderResult<Unit>`

`Ready` → `Recording`. Resets `elapsed` to zero and starts the ticker. Not legal from `Paused` —
use `resume`. On engine failure the empty file is deleted and `state` becomes `Failed`.

### `fun pause(): RecorderResult<Unit>`

`Recording` → `Paused`. Freezes `elapsed`; the file stays open. If the platform refuses,
returns `EngineFailure(PAUSE, cause)` and **the recorder stays in `Recording`** — an engine that
would not pause is still capturing.

### `fun resume(): RecorderResult<Unit>`

`Paused` → `Recording`, continuing `elapsed` from where it froze. On engine failure the recorder
stays `Paused`.

### `suspend fun stop(): RecorderResult<RecordedFile>`

`Recording` / `Paused` → `Completed`. Finalizes the file, releases the native handle and the
microphone, and returns the file with its duration. The recorder can be re-prepared without being
released.

Suspending: finalizing the container is the slowest call in the module, and it runs on the
factory's `coroutineContext`.

Not abandoned by cancellation: if the calling coroutine is cancelled, the stop still runs to the end
and `state` becomes `Completed` (or `Failed`); the caller observes its cancellation no later than its
next suspension point. A
half-finished stop would leave `state` saying `Recording` over an engine that had already stopped.

From `Interrupted` the file is already finalized: `stop` returns it as a success and leaves `state`
unchanged. A `stop` that loses the race against a system event whose finalize already ran returns
the same way.

On engine failure `state` becomes `Failed(error, outputPath)` and **the partial file is kept** — a
library does not delete a user's audio because the encoder complained on close. The path is carried
on the state so you can find the file; `cancel()` deletes it.

A file that is no longer there when the encoder has finished — deleted, or replaced by a directory,
by a cache cleaner, the user or another process while the recording ran — is the same failure:
`EngineFailure(STOP, cause)` with an `IllegalStateException` as `cause`, and `state` becomes
`Failed(error, outputPath)`. `Completed` never names a path that is not an existing regular file;
`cancel()` clears what is left at that path: a file, a link or an empty directory is removed; a
non-empty directory that replaced the file is left alone, on iOS as on Android.

### `suspend fun cancel(): RecorderResult<Unit>`

`Ready` / `Recording` / `Paused` → `Idle`. Releases the native handle, deletes the partial file,
resets `elapsed`. Also legal from `Interrupted` (deletes the interrupted file) and from a `Failed`
that carries an `outputPath` (deletes the file it left behind). Illegal from `Completed` on
purpose — a finished recording is yours to keep or delete — and from a `Failed` with no path. A
system event that ended the recording before `cancel` started is not undone: the file it left is
deleted, which is what a discard means; one that arrives while `cancel` runs is ignored.

Suspending: it deletes a file, and the deletion runs on the factory's `coroutineContext`. Like
`stop`, it is not abandoned by cancellation — it finishes and reaches `Idle`; the caller observes its
cancellation no later than its next suspension point.

Best-effort by design — an engine that throws while being stopped does not prevent the deletion or
the return to `Idle`, and this still returns `Success`.

A worker context that refuses the work (an executor that was shut down) still releases the recorder and
deletes the file, on the calling thread.

### `fun release()`

Terminal disposal: releases the native handle and microphone, cancels the ticker, sets `state` to
`Released`. An in-progress recording is stopped first and **its file is kept**; call `cancel()`
first if you want it deleted. Releasing from `Ready` is the one exception: that file was never
recorded into and nothing could ever clean it up afterwards, so it is deleted.

Safe to call while a `prepare()` is still in flight — the preparation undoes itself when it
finishes (freeing the handle and deleting the file it created), rather than resurrecting a released
recorder. As with a finalization, `release()` then does not touch the native recorder: the
preparation's tail, on its caller's coroutine, frees it, so the microphone is free a moment after
`release()` returns.

When a finalization is in flight (a `stop()`, a `cancel()` or a system event is closing the file off
the lock), `release()` returns at once and does not touch the native recorder: the finalization owns
it, frees it when it completes, and its outcome is not published over `Released`. The microphone is
therefore free a moment after `release()` returns, not necessarily before.

**Not suspending, unlike `stop` and `cancel`, and deliberately so.** Release belongs on a teardown
path — `onCleared`, `doOnDestroy`, `deinit` — and those are exactly the places where the matching
coroutine scope has already been cancelled, so a suspending `release` would be uncallable where it
is most needed. It does its work inline on the calling thread instead; releasing while a long
recording is open is therefore the one place this library can block you.

Idempotent, never throws, never fails. After it, every operation returns `AlreadyReleased`.

## `RecorderState`

```kotlin
public sealed interface RecorderState {
    public data object Idle : RecorderState
    public data object Preparing : RecorderState
    public data class Ready(public val outputPath: String) : RecorderState
    public data class Recording(public val outputPath: String) : RecorderState
    public data class Paused(public val outputPath: String, public val elapsed: Duration) : RecorderState
    public data class Completed(public val recording: RecordedFile) : RecorderState
    public data class Interrupted(
        public val recording: RecordedFile,
        public val reason: InterruptionReason,
    ) : RecorderState
    public data class Failed(
        public val error: RecorderError,
        public val outputPath: String? = null,
    ) : RecorderState
    public data object Released : RecorderState
}
```

`Failed` is kept rather than reset to `Idle` so a screen rendering from `state` can show the failure
without also inspecting return values. Preparing again clears it. `Failed.outputPath` is the file the
failure left behind — a failed `stop()`, or a `RecordingLost` whose file was kept; `null` when the
failure cleaned up after itself. `cancel()` is legal exactly when it is non-null.

`Interrupted` — *since 2.2.0* — means the system, not the app, ended the recording and
`recording` is a finalized, playable file holding everything captured until then; `recording.duration`
is `elapsed` as it was frozen. The recorder holds no native resource in this state, and the file is
yours as after `Completed`: `stop()` returns it again, `cancel()` deletes it, `prepare()` and
`release()` leave it alone. Never emitted for a `stop()` or `cancel()` of yours.

### Extensions

```kotlin
public val RecorderState.isRecording: Boolean   // true only in Recording
public val RecorderState.isActive: Boolean      // Recording or Paused — an output file is open
public val RecorderState.outputPath: String?    // Ready/Recording/Paused/Completed/Interrupted/Failed, else null
```

## `RecordedFile`

```kotlin
public data class RecordedFile(
    public val path: String,
    public val duration: Duration,
)
```

An existing, closed audio file: `stop()` checks that the path is a regular file after the encoder
finished and answers a failure otherwise. `duration` is measured by the recorder (wall clock between `start`
and `stop`, excluding paused time), accurate to roughly one tick — not read back from the encoded
file.

## `RecorderResult`

```kotlin
public sealed interface RecorderResult<out T> {
    public data class Success<out T>(public val value: T) : RecorderResult<T>
    public data class Failure(public val error: RecorderError) : RecorderResult<Nothing>
}

public fun <T> RecorderResult<T>.getOrNull(): T?
public fun <T> RecorderResult<T>.errorOrNull(): RecorderError?
public val RecorderResult<*>.isSuccess: Boolean
```

Not `kotlin.Result`: `Result` can only carry a `Throwable`, and none of these outcomes is
exceptional. Wrapping them in synthetic exceptions would invite `getOrThrow()` and put the crash
back.

## `RecorderError`

```kotlin
public sealed interface RecorderError {
    public data object PermissionDenied : RecorderError
    public data class IllegalState(val state: RecorderState, val operation: RecorderOperation) : RecorderError
    public data class AlreadyReleased(val operation: RecorderOperation) : RecorderError
    public data class DirectoryNotWritable(val path: String, val cause: Throwable? = null) : RecorderError
    public data class InsufficientStorage(val path: String, val requiredBytes: Long, val availableBytes: Long) : RecorderError
    public data class UnsupportedFormat(val format: AudioFormat) : RecorderError
    public data class EngineFailure(val operation: RecorderOperation, val cause: Throwable? = null) : RecorderError
    public data class RecordingLost(val reason: InterruptionReason, val cause: Throwable? = null) : RecorderError
    // Since 8.0.0:
    public data class MicrophoneBusy(val owner: RecordingId?) : RecorderError
    public data class UnsupportedProcessing(val feature: ProcessingFeature, val reason: Unsupported) : RecorderError
    public data class UnsupportedSource(val reason: Unsupported) : RecorderError
    public data class UnsupportedCodec(val output: OutputId, val reason: Unsupported) : RecorderError
    public data class InputUnavailable(val reason: Unsupported?) : RecorderError
    public data class OutputOpenFailed(val output: OutputId, val error: OutputError) : RecorderError
    public data class StartRefused(val reason: StartRefusal) : RecorderError
}

public enum class RecorderOperation { PREPARE, START, PAUSE, RESUME, STOP, CANCEL }
```

Typed causes, never display strings — mapping one onto copy in the right language is the app's job.

`EngineFailure` is always the result of a call you made. A recording the system ends on its own is
reported through `RecorderState.Interrupted` (file finalized) or `RecordingLost` (not), never
through `EngineFailure`. Its `cause` is `null` when the platform reported failure by returning
`false` rather than throwing, which `AVAudioRecorder` mostly does; `availableBytes` is `-1` when the
platform could not report free space (in which case the check passes rather than refusing on an
unknown).

`RecordingLost` — *since 2.2.0* — means the system ended the recording for `reason` and the file
could **not** be finalized (including one that was deleted or replaced by a directory while it was
recorded); `cause` is the finalize failure where there was one. It is carried by
`RecorderState.Failed` only, never returned from a call. The file is kept
(`Failed.outputPath`) and may be unplayable: an unfinalized MPEG-4 (M4A) file usually is, an AAC
(ADTS) file usually plays. For a recorder that was only prepared there is no audio, the empty file
is deleted and the path is `null`.

## `InterruptionReason`

*Since 2.2.0.*

```kotlin
public sealed interface InterruptionReason {
    public data object AudioSessionInterrupted : InterruptionReason
    public data object MicrophoneSilenced : InterruptionReason
    public data object StorageLow : InterruptionReason
    public data object InputDeviceLost : InterruptionReason      // since 8.0.0
    public data object ProjectionStopped : InterruptionReason    // since 8.0.0
    public data class EngineDied(public val platformCode: Int? = null) : InterruptionReason
}
```

| Reason | Raised when | Platform |
|---|---|---|
| `AudioSessionInterrupted` | the audio session was taken by the system: a call, Siri, an alarm, another app; also the app having been suspended without the `audio` background mode | iOS |
| `MicrophoneSilenced` | the OS kept the recorder running but silenced its input — a call, another app with priority, or capture from the background without a microphone foreground service — and it stayed silenced for about 400 ms. `elapsed` is frozen at the moment the silencing began. Not raised from `Paused`; not detectable on API 24–28 | Android 10+ |
| `StorageLow` | free space fell below the reserve the library keeps for finalizing (polled every two seconds while recording, at most four apart, independent of `durationUpdateInterval`, counted from the start of the recording, not from each resume), or `MediaRecorder` reported `MAX_FILESIZE_REACHED`. That is usually the size limit set at prepare, but the platform has a limit of its own too: MPEG-4 recording stops at the largest file the volume can hold (about 4 GiB on FAT32, reached through `directoryPath` on removable storage), which is reported the same way. Switched off by `minimumFreeSpaceBytes = 0` | both |
| `EngineDied(platformCode)` | the media service died or reported an error: Android `MEDIA_ERROR_SERVER_DIED` / `MEDIA_RECORDER_ERROR_UNKNOWN`, iOS encode error or a recorder that finished unsuccessfully, an `AVAudioSession` media-services reset | both |

`EngineDied.platformCode` is the platform's own number, and `null` where it has none. Android: the
error's `what`, except `MEDIA_RECORDER_ERROR_UNKNOWN` with a non-zero `extra`, where it is `extra`.
iOS: the `NSError` code for an encode error; `null` for a recording that finished unsuccessfully
and for a media-services reset.

Only the first event of a recording counts. The engine's listener is detached when a finalization
begins, so a second event cannot arrive afterwards; one that was already queued when it was detached
is dropped, and never replaces or refines the reason the first one carried.

## `AudioRecorderConfig`

```kotlin
public data class AudioRecorderConfig(
    public val storage: RecordingStorage = RecordingStorage(),
    public val format: AudioFormat = AudioFormat.M4A,
    public val sampleRate: Int = 44_100,
    public val channelCount: Int = 1,
    public val bitRate: Int = 128_000,
    public val durationUpdateInterval: Duration = 100.milliseconds,
    public val minimumFreeSpaceBytes: Long = 8L * 1024 * 1024,
    public val levelUpdateInterval: Duration = 50.milliseconds, // since 1.9.0
    public val levelFloorDbfs: Float = -50f,                    // since 1.9.0
)
```

Companion: `DEFAULT_SAMPLE_RATE`, `DEFAULT_CHANNEL_COUNT`, `DEFAULT_BIT_RATE`,
`DEFAULT_DURATION_UPDATE_INTERVAL`, `DEFAULT_MINIMUM_FREE_SPACE_BYTES`,
`DEFAULT_LEVEL_UPDATE_INTERVAL`, `DEFAULT_LEVEL_FLOOR_DBFS`, and `HIGH_QUALITY` (stereo 48 kHz at
256 kbit/s; the level settings stay at their defaults).

`levelUpdateInterval` is how often `level` publishes while it is being measured. `levelFloorDbfs` is
the input loudness that reads as `0f`. The `-50` default sits above typical room noise on a phone
microphone (around -55 to -45 dBFS) and below normal speech (around -30 to -10). There is no on/off
flag for metering: its cost is controlled by whether `level` is collected.

`sampleRate`, `channelCount`, `bitRate`, `durationUpdateInterval`, and `levelUpdateInterval` must be
positive; `levelFloorDbfs` must be finite and negative (so `NaN` and the infinities are rejected);
`minimumFreeSpaceBytes` must not be negative, and `0` disables the free-space check and, with it,
the free-space watchdog that runs while recording (half of it, at least 2 MiB and never more than
the value itself, is the reserve whose crossing ends a recording as `Interrupted(StorageLow)`;
see [`05-platform-notes.md`](05-platform-notes.md#when-the-system-ends-a-recording)). Violations
throw `IllegalArgumentException` at construction — these are literals a developer writes, so a wrong
one is a bug to fix at the call site, not a runtime condition an app recovers from.

## `RecordingStorage`

```kotlin
public data class RecordingStorage(
    public val directoryPath: String? = null,
    public val directoryName: String? = null,
    public val fileNamePrefix: String = "recording",
)
```

- `directoryPath` — absolute directory (absolute on the file system the code runs on: `/…` on Android and iOS, `C:\…` or `\\server\share\…` on a Windows JVM, which is where host tests of an Android module run); a blank or relative path is rejected in `init`. On a Windows JVM a `/…` path is drive-relative, not absolute, so it is rejected too (since 5.0.0; earlier a host test on Windows could pass one): build the path from the host, for example `File(tempDir, "rec").absolutePath`. On Android and iOS nothing changes. `null` means `<app-private files>/<directoryName>`.
- `directoryName` — relative directory under the app-private base; may be nested (`a/b`) but must not start with `/` or contain a `.` or `..` segment; rejected in `init`. `null` means the consumer's own
  application id / bundle identifier. Ignored when `directoryPath` is set.
- `fileNamePrefix` — leading part of a generated name (`<prefix>_<epochMillis>_<token>.<ext>`). Must not be
  blank and must not contain `/` or `\`.

Blank strings throw `IllegalArgumentException`; `null` selects the default.

## `AudioFormat`

```kotlin
public enum class AudioFormat(public val extension: String) { M4A("m4a"), AAC("aac"), WAV("wav") }
```

`WAV` is iOS-only; requesting it on Android fails `prepare` with `UnsupportedFormat`. There is no
MP3 — see [`03-guide.md`](03-guide.md#choosing-a-format).

## Types of the 8.0.0 contract

Public since 8.0.0: `prepare` takes a `RecordingRequest`. Invalid literal arguments throw
`IllegalArgumentException`.

| Type | Holds | Bounds |
|---|---|---|
| `RecordingRequest`, `RecordingId` | everything one recording needs | `preRoll` 0..60 s; `minimumFreeSpaceBytes` >= 0; id non-blank, <= 128 |
| `AudioSources`, `DeviceAudioScope`, `TrackLayout` | what is recorded | mix gains 0..4; `combined` takes one microphone and one device source |
| `CaptureFormat`, `ActualFormat`, `wav.PcmFormat` | requested and delivered format | capture 8000..192000 Hz, 1..8 channels, chunk 1 ms..1 s |
| `ProcessingRequest`, `AppliedProcessing` | processing asked for and applied | off by default |
| `InputSelection`, `AudioDeviceId`, `AudioDeviceInfo`, `ActualInput` | which microphone | |
| `RecordingOutputs`, `StreamOutput`, `WavOutput`, `EncodedOutput`, `ProcessorOutput`, `Codec`, `AudioProcessor` | where the audio goes | at least one output, distinct `OutputId`s; AAC 16000..320000, Opus 6000..510000 and complexity 0..10, FLAC 0..8. Opus files are named `.opus`; `application` and `complexity` are hints a platform encoder may ignore: it then keeps its own defaults (Android has no application setting) |
| `SplitPolicy`, `StartTrigger`, `Monitoring`, `LevelSettings`, policy enums | how it behaves | a split limit of at least 1 s or 64 KiB; level window 1 ms..10 s |
| `PreparedRecording`, `PlannedFile`, `RecordingResult` | what was opened and produced | |
| `AudioChunk`, `LevelReading`, `RecordingEvent`, `LossCause`, `OutputError` | live audio and events | `AudioChunk` has identity equality |
| `AudioInputs`, `Support`, `Unsupported`, `SupportReport`, `ProcessingFeature`, `StartRefusal` | advance answers | |
| Android `AudioSources.deviceAudio(projection, usages)`, `CapturedUsage` | device audio through `MediaProjection` | `usages` not empty |
| iOS `AudioSources.broadcastExtension`, `BroadcastAudioChannel`, `BroadcastTrack`, `BroadcastOutputs` | broadcast-extension audio | names non-blank |

`engine.AudioInputEngine`, `EngineSink`, `EncoderPort`, `MonitorPort` and their types are `@ToolkitInternalApi`.

## WAV (8.0.0, package `...audio.recorder.wav`)

- `WavCodec`: `maxDataBytes`, `headerBytes` (44, 68 or 80), `header`, `encodePcm16`, `encodePcm24`,
  `decodePcm16ToFloat`, `quantize`. Integer conversion scales, rounds ties away from zero and clamps; NaN is 0.
- `openWavWriter(files, path, format, options)` returns `WavResult<WavWriter>`. `WavWriter.write`, `finish`,
  `abandon`: the header is exact after every write, the first failure sticks and `finish` keeps what was confirmed,
  `SizeLimitReached` leaves the writer usable, use after `finish`/`abandon` is `Closed`. Not thread-safe.

## `Codec.Opus` options the platform encoders cannot honour (8.0.0)

A system encoder records with its own defaults where it has no setting, and the recording is not refused:

| Option | iOS | Android |
|---|---|---|
| `application` | not used | not used |
| `complexity` | not used | passed to the encoder |

On iOS `bitRate` becomes the nearest rate the encoder offers for the format.

## Files of a recording

Generated names are `<prefix>_<millis>_<token>_<outputId>[_t1]_p<NN>.<ext>`; with an explicit path, part 1 keeps it
and later parts get `_p<NN>` before the extension. A duration limit is exact; a byte limit is exact for WAV and
applied between writes for encoded files. A file output that falls further behind than its backlog ends with
`OutputError.Backlog` after writing what was queued. On iOS files are created with `CompleteUnlessOpen`; a split
recording that goes on while the device is locked has not been observed on a device yet.

## Monitoring (8.0.0)

Hearing yourself starts with `start()`, not with `prepare()`, stops while the recording is paused and returns on
`resume()`. `prepare()` refuses a `monitoring` the platform cannot do now with `RecorderError.UnsupportedSource`. When
the headphones or the output are lost, or the monitor cannot be started again, the recording goes on and
`RecordingEvent.MonitoringStopped` is told; the next `resume()` tries again.

## Mixed microphone and device audio (8.0.0)

With `TrackLayout.Mixed` the two sources are added in the recorder, after conversion to the requested rate, so the
engines may deliver different rates. The sources are aligned once, by the capture time of their first blocks (by the
arrival time where an engine gives none): the later one is preceded by silence, the earlier one loses its head. What one
source lacks while the mix goes on is silence in the file and a `RecordingEvent.AudioLost` naming its `track`
(0 microphone, 1 device audio). `LossCause.SourceStalled` covers a source that delivers nothing for a while or started
late: it is told once per stall, when the source is back or at stop, with the position where the stall began. A source
that comes back is aligned again by its capture time, so none of the audio it delivers afterwards is dropped. The
monitor hears the microphone only.

Capture times of the two sources more than 2 s apart at their first blocks are taken to come from different clocks:
the mix is then lined up by arrival time, and separate tracks are not lined up.

## Separate tracks of combined sources (8.0.0)

With `TrackLayout.Separate` both tracks are positions on one time line, taken from the capture time of their first
blocks (again after a pause): frame 0 is the same instant in both files, the track that started later is preceded by
silence and reported as `LossCause.SourceStalled`. An engine that gives no capture time cannot be lined up: its track
starts at its first frame.

## `BroadcastAudioForwarder` (iOS only)

```kotlin
public class BroadcastAudioForwarder(channel: BroadcastAudioChannel, outputs: BroadcastOutputs = BroadcastOutputs()) {
    public fun forward(sampleBuffer: CMSampleBufferRef, type: RPSampleBufferType)
    public fun broadcastFinished()
}
```

The broadcast upload extension's side of `BroadcastAudioChannel`. Create one in the extension's
`RPBroadcastSampleHandler`, pass every sample buffer to `forward` (only `audioApp` and `audioMic` are used) and call
`broadcastFinished` at the end. It writes a ring file per track into the App Group container. Calls come from one
thread at a time. While it forwards it writes a heartbeat into the ring every 500 ms, so a silent broadcast is not
taken for a dead one; `broadcastFinished` stops it. It never throws while forwarding: without the App Group, or for a format other than 16-bit or Float32
linear PCM with one or two channels, the audio is dropped. The app records from the channel with
`AudioSources.broadcastExtension`.

With `BroadcastOutputs(wav = true)` and/or `flac = true` the extension also writes files of its own, whether or not the
app runs. App audio and microphone each get their own, of 16-bit samples at the rate and channel count ReplayKit
delivers: `<App Group container>/<directoryName>/<channelName>-<app|mic>-<startMillis>_p<NN>.<wav|flac>`, where
`startMillis` is the epoch time the forwarder was created at and `NN` counts from 01, for WAV and FLAC files
separately, so equal numbers need not hold the same audio. A new part starts when the format changes and when a WAV
file is full (4 GiB). The files have the `CompleteUnlessOpen` protection class. A WAV header is
exact after every buffer and a FLAC file keeps every whole frame, so a killed extension leaves readable files. A file
that cannot be written (a full disk) is given up and the forwarding goes on; an app recording from the channel is told
once with `RecordingEvent.ExtensionFileFailed`, and an app that is not recording is not told. The app reads, moves and
deletes the files; the library never does. While the device is locked the app cannot open them (`CompleteUnlessOpen`
lets only the handle that is already open go on). The memory and CPU limits of an extension have not been observed with these
files on a device yet.