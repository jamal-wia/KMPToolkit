# kmptoolkit-audio-player-video-bridge — Overview

An **internal artifact**. You do not add it to your build and nothing in it is a promise to you.
It is the plumbing between the two desktop audio engines, `kmptoolkit-audio-player-javafx` and
`kmptoolkit-audio-player-vlcj`, and the desktop video engines they run on. It is JVM-only.

It holds one thing: `videoBackedPlaybackEngine(...)`, which wraps a `VideoPlaybackEngine` as a
`PlaybackEngine`. Both audio engine artifacts call it with their own video engine, so the mapping
between the two engine contracts exists once, with one test suite, instead of twice.

## Why it exists

A desktop audio engine does what the video engine already does for a video with no picture: open a
file, an asset or a URL, start, pause, seek, change the rate and the volume, loop, and report the end,
a stall or a failure. The video engines are hardened (their JVM suites are the largest in the
repository), so the audio engines reuse them rather than fork them. Moving the shared code into a new
module was rejected because it would break the video ABI or keep the dependency anyway.

The adapter is a separate artifact, not code in the audio core and not a copy in each engine
artifact: the core would carry desktop plumbing in its ABI, and two copies would drift.

## What it means for you

- **Do not depend on it directly.** It is pulled in by the two audio engine artifacts, which use it
  as an `implementation` dependency, so it reaches your runtime classpath and not your compile
  classpath.
- **Every public symbol is `@ToolkitInternalApi`** and may change or disappear in any release,
  including a patch release, without a changelog `Breaking` heading. If your code needs
  `@OptIn(ToolkitInternalApi::class)` to call it, you depend on an implementation detail.
- **No video type reaches your compile classpath through the audio engines.** The one function here
  that takes a `VideoPlaybackEngine` is opt-in-gated and called only by the engine artifacts.
- **It is on the BOM** like every artifact named `kmptoolkit-*`, so a classpath cannot hold two
  releases of it.

## What the adapter does

| `PlaybackEngine` | Behaviour |
|---|---|
| `setListener` | Completion and buffering are forwarded, a failure goes through the engine artifact's failure mapping, a picture size is ignored. `null` detaches; a callback that arrives late from a detached or replaced listener is dropped, also when the video engine threw from the call, whatever it stored before it threw (the exception propagates and the engine holds no live listener until a later call installs one). Overlapping calls from several threads are safe: the engine ends up with the listener of the call that started last, and an event reported while the same listener is being installed again is not lost. |
| `load` | An asset path that is blank once its leading `/` are stripped is refused with `IllegalArgumentException` (through the failure mapping) without reaching the class path or the video engine. A `load` that ends there, or in a failed or cancelled lookup, still releases the video engine first, and a failure or cancellation of the video engine's own `load` releases it when an earlier source was still loaded, so the source loaded before does not survive a `load` that did not succeed. Any other asset path is resolved against the class loader on `Dispatchers.IO`, in a lookup the caller can abandon: cancelling `load` (or the player's load timeout) ends it promptly even when the class loader blocks without honouring interrupts, and the abandoned lookup finishes on its own with its result dropped (it never reaches the video engine). Lookups run on views of `Dispatchers.IO` that are not its own limit: at most 16 threads per engine and 64 per process for all engines of this module together (the JavaFX and vlcj audio engines; stuck lookups of a disposed engine still count until they return). Lookups stuck in a class loader that never returns therefore cannot grow without bound however many engines come and go, and never starve the application's own use of `Dispatchers.IO`. Four engines stuck at their share exhaust the process bound; after that the loads of every such engine queue until the caller cancels or the load timeout ends them (a typed error, no hang, no new threads). A queued lookup that was cancelled never starts and is dropped from the queue at once, with everything it captured (the path, the engine), so retries against a saturated engine do not accumulate. Only asset loads are pooled: `File` and `Remote` loads reach the video engine at once. An engine artifact whose video engine asks the class loader about the asset again can take the answer of the lookup (name and URL, or the miss) through the overload with `onAssetResolved`, which runs before the video engine's `load`; the JavaFX engine does, so the application's class loader is not asked twice. A leading `/` is stripped, then the path as given, then each configured asset directory in order. The first classpath resource that exists is opened; on a miss the stripped path goes on and the video engine reports the missing file. A failure of the video engine's `load` is rethrown through the failure mapping; a `CancellationException` of the video engine is rethrown as it is only when the caller itself was cancelled, and one that arrives while the caller is still active is the engine's own and goes through the failure mapping like any failure (so no video type survives in its cause chain). A `CancellationException` thrown by the asset lookup is rethrown as it is. |
| `seekTo` | Capped at `Long.MAX_VALUE / 1_000_000` (the player caps it already). |
| `dispose` | Forwarded to the video engine exactly once. |
| `durationMs`, `positionMs` | Forwarded, but never negative: a negative reading of the video engine is `0` (unknown), as the audio contract asks. |
| everything else | Forwarded to the video engine unchanged. |

## What it is not

- Not a second state machine: it holds no player state. The state machine is the common
  `createAudioPlayer`.
- Not a place for a platform fix. A defect in playback belongs to the video engine, which the video
  suites cover; the adapter only maps.

## Read next

- `docs/kmptoolkit-audio-player/` — the audio player this plumbing serves.
- `docs/01-architecture.md` § "Desktop targets" — why the audio core has a `jvm` target and no engine.
