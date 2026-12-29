# kmptoolkit-core — Overview

An **internal support artifact**. You do not add it to your build, and almost nothing in it is a
promise to you. It exists so that two modules can share a piece of code without either one
publishing it as its own API. The one exception is the public opt-in marker `@ToolkitInheritanceApi`
(below), which is a promise.

It holds these things:

- **`@ToolkitInheritanceApi`** — the public opt-in marker for interfaces only KMPToolkit implements
  (`AudioPlayer`, `VideoPlayer`, `VideoControlsScope`). One marker means one suite-wide meaning, and
  a file touching two players imports one class. It lives here because every module that carries it
  already depends on this artifact. Unlike everything else here it is public API, covered by the
  compatibility promise; implementing a marked interface is the consumer's opt-in risk.

- **`@ToolkitInternalApi`** — the opt-in marker for API that crosses a module boundary inside the
  suite without being part of anyone's public contract (the platform player behind a video surface,
  for instance).
- **`StateMachineLock`** (with its `ReentrantLockHandle` and `newReentrantLock()`) — the lock the
  audio player, the video player and the audio recorder serialize their state machines with.
- **`SharedIdleTimer`** (iOS only, with `IdleTimerHolder` and `IdleTimerHold`) is the one
  reference-counted holder of `UIApplication.idleTimerDisabled`. The system-bars wake lock and the
  video surface both keep the screen on through it.
- **`SharedAudioSession` and `SharedAudioEngine`** (iOS only, package `...core.audio`) — the one
  place that configures the process-wide `AVAudioSession` from what its holders need, and the one
  `AVAudioEngine` the suite's audio shares. The recorder, the audio player and the video player use them.
- **`EndOfPlaybackArbiter` and `EndOfPlaybackPort`** (iOS only) — the end-of-playback rule both `AVPlayer` engines,
  of the audio player and the video player, apply to an end, a seek and a looping restart.
- **`AppAudioBus`** (iOS only, same package) — how the audio of the suite's `AVPlayer`s, which does not
  pass through that engine, reaches app-audio capture.
- **The Android audio owners** (`AudioModeOwner` and `CommunicationDeviceOwner`, package `core.audio`): the only places the
  suite changes the process-wide audio mode and communication device, reference counted; the last release withdraws the process's requests (and puts back an external communication device that was in force before the first one).
- **The desktop audio host** (`DesktopAudioHost`, `jvm`, package `core.audio`): the one seam capture and playback open
  their desktop streams through. It runs on Java Sound; on JDK 22+ a native host of the `ffm` compilation serves macOS
  (CoreAudio), Windows (WASAPI) and Linux (PulseAudio).

## Why it exists

`StateMachineLock` used to exist twice: a copy in `kmptoolkit-video-player` and one in
`kmptoolkit-audio-player`, identical but for a paragraph of KDoc. The audio recorder needs it too,
and a third copy of a concurrency primitive is exactly the kind of duplication that drifts — one
copy gets a fix, the others keep the bug. Putting it in one module that the others depend on keeps
a single implementation and a single test suite.

The idle-timer holder is here for a related reason. `UIApplication.idleTimerDisabled` is one
switch per process. `kmptoolkit-systembars` and `kmptoolkit-video-player-compose` each wrote it on
their own, and each undid the other: a wake-lock release let the screen sleep mid-video, or a video
surface restored a value saved while the wake lock held it, leaving the timer disabled for good.
One holder that both modules depend on is the only place a shared count can live.

The marker moved here for the same reason: it was declared in `kmptoolkit-video-player`, so any
other module wanting to mark something internal would have had to depend on a video player.

The audio session is one per process too. A module that sets the category on its own takes it from
whoever set it before: a player load could take the input from a running recording. The shared
coordinator counts holds and computes the configuration from all of them. The shared engine exists
for the same reason, and so that playback can be the echo reference of the capture.

## What it means for you

- **Do not depend on it directly.** (To opt in to `@ToolkitInheritanceApi` on `AudioPlayer` or `VideoPlayer` you need
  no build change either: `kmptoolkit-audio-player` and `kmptoolkit-video-player` expose this artifact as an `api`
  dependency, so the import resolves.) It is pulled in
  transitively by the modules that use it:
  `kmptoolkit-audio-player`, `kmptoolkit-audio-recorder`, `kmptoolkit-video-player`, `kmptoolkit-location`, `kmptoolkit-files`, `kmptoolkit-permission`, `kmptoolkit-scheduler` (iOS), `kmptoolkit-scheduler-ringing` and the
  `jvm` source set of `kmptoolkit-storage` expose it as an `api` dependency (their `@ToolkitInternalApi` and
  `@ToolkitInheritanceApi` declarations have to be resolvable from the modules that opt in), while
  `kmptoolkit-storage-jna` and `kmptoolkit-systembars` (on iOS) use it as an
  implementation detail.
- **`@ToolkitInternalApi` means no compatibility promise.** Every `@ToolkitInternalApi` symbol in this
  artifact can change or disappear in any release, including a patch release, without a changelog `Breaking` heading. If
  your code needs `@OptIn(ToolkitInternalApi::class)` to compile, you are depending on an
  implementation detail.
- **It is on the BOM** like every other artifact, so a classpath cannot end up with two different
  releases of it.
- **It publishes `jvm`** (with `kotlinx-coroutines-core` as an `api` dependency there) because modules that publish `jvm` depend on it: `kmptoolkit-video-player`,
  `kmptoolkit-audio-player`, `kmptoolkit-audio-recorder`, `kmptoolkit-location` and `kmptoolkit-files` (on every target), the `jvm` source set of `kmptoolkit-storage`
  and `kmptoolkit-storage-jna` — a module cannot depend on one that lacks a target of its own. See
  `01-architecture.md` § "Desktop targets".

## What this is not

- **Not a utilities module.** Code does not move here because two modules *might* want it; it moves
  when a second module demonstrably needs the same implementation.
- **Not a place for public API.** Anything a consumer is meant to call lives in the module that
  owns the capability. The inheritance marker is the single exception, because it is a suite-wide
  rule rather than a capability: no one module owns "only KMPToolkit implements this".

## Read next

- [`02-getting-started.md`](02-getting-started.md) — why there is nothing to set up
- [`03-guide.md`](03-guide.md) — the one scenario where you meet this artifact: an opt-in error
- [`04-api-reference.md`](04-api-reference.md) — the symbols and their contracts
