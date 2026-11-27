# kmptoolkit-video-player-vlcj — Testing

## Testing code that uses this engine

Don't use this engine in your unit tests. Code that drives a `VideoPlayer` is tested with the fake
engine from `kmptoolkit-video-player-testing` — see the core module's
[`06-testing.md`](../kmptoolkit-video-player/06-testing.md). That keeps your tests independent of
whether VLC is installed on the CI machine, and of real time.

What is left for this artifact is the thin wiring in your desktop source set — the call to
`createVlcjVideoPlayer()` and your reaction to `isVlcAvailable()` being `false`. For the latter,
put the check behind a function your code takes as a parameter:

```kotlin
class DesktopVideoScreenModel(
    private val vlcAvailable: () -> Boolean = ::isVlcAvailable,
) { /* ... */ }

@Test
fun `without VLC the install hint is shown`() {
    val model = DesktopVideoScreenModel(vlcAvailable = { false })
    // assert the hint state
}
```

No `-testing` artifact exists for this module: there is nothing VLC-specific left to fake once the
player itself is faked.

If you do want an end-to-end test against real VLC, skip it where VLC is missing instead of failing:

```kotlin
@BeforeTest
fun requireVlc() {
    org.junit.Assume.assumeTrue("VLC not available", isVlcAvailable())
}
```

## This module's own tests

`./gradlew :kmptoolkit-video-player-vlcj:jvmTest` runs two groups.

**Always run — no VLC needed.** The engine talks to libvlc only through a small internal seam
(`VlcRuntime` / `VlcNativePlayer` / `VlcPlayerCallbacks` in `VlcBackend.kt`); the production side of
it (`VlcjRuntime`) is a one-to-one translation onto VLCJ with no logic, so every rule of the engine is
tested against `FakeVlcRuntime`, which keeps VLC's threading shape (events on an "event thread",
`submit` on a separate "task thread") and records each native call with its thread.

- `VlcjVideoEngineSessionTest` — the engine's session logic: parsed duration and display size;
  parse failure, timeout and a local source without tracks; cancelling a load that waits for the
  parser; one libvlc instance across loads, releases and failed loads, freed by `dispose` after its
  players on the teardown thread, and retried after a failed creation; pause ignored and seek
  remembered before the first start; the pending seek and the settings applied once output starts,
  on the task thread; settings during playback; buffering reported only once loaded and only on
  change; completion once, not while looping; a seek after the end staying paused until `start`;
  playback errors; a listener calling back into the engine from `onCompleted` or another callback
  (re-submitted, never run on the event thread); transport calls reaching libvlc in call order across
  the app's thread and VLC's (a `pause` after a restart queued from `onCompleted` wins, an app call
  never overtakes one submitted from a callback, a pending seek never undoes a later one); a seek standing as the playhead while earlier calls are still queued or a clock reading from before it arrives, and the hold ending on a time near the target; the parsed display size winning over the decoder's
  stored size, which is only a fallback; a fresh pixel array per frame; after `release` no callback,
  frame or native call; `release` returning while libvlc is still stopping a stalled input, with
  stop → release on the teardown thread; `release` from inside a callback; a new load silencing the
  old source; the temporary asset copy deleted after its player is released, and when a cancellation
  lands right after resolution or during discovery; nothing slow on the calling thread.
- `VlcjAbandonedResolutionFixAdvB2Test` — the source resolution is owned by the engine and only awaited by the load: a
  cancelled load returns while the resolution ignores interrupts, the abandoned resolution deletes its temporary copy
  when it finishes (a load that is not cancelled keeps it until release), a late failure throws onto no thread and the
  engine still loads, and a cancellation landing after the resolution completed still deletes the copy.
- `VlcjStarvationSuspectsAdvB3Test`, `VlcjResolutionBoundFixAdvB3Test` — stuck abandoned resolutions are bounded per
  engine (16) and per process (64, engine churn included; with the family exhausted a healthy engine's load queues and runs once a thread frees) and a healthy engine still resolves; the bound is reached
  exactly, never exceeded, a queued resolution runs when a thread frees and a cancelled queued one never starts.
- `VlcjQueueRetentionSuspectsAdvB4Test` — cancelled resolutions queued behind a saturated engine are not retained.
- `VlcjDiscoveryCancelSuspectsAdvB4Test`, `VlcjAbandonedOpenFixAdvB4Test` — a load cancelled during libvlc discovery
  returns promptly (the step ignores interrupts) and the next load of the engine works. Their two tests about the libvlc
  instance creation (a cancelled load returns promptly, an abandoned creation makes no native player) are ignored until
  the planned follow-up fix.
- `VlcjSetTimeInputLockAdversarialTest` — a model of libvlc 3, whose `set_time` waits for the event callback
  that is running (measured against libvlc 3.0.21): a seek, and the pending seek applied at Playing,
  never wait for a callback that waits for the engine; `release` from inside a callback while another
  thread's seek waits for it neither deadlocks nor frees the player under the seek; a seek in flight
  against a release on another thread frees the player only after the seek returned and starts nothing
  after `release` returned; a clock reading taken while a seek arrives from a VLC thread does not
  replace its target; a listener called from the load's size report that calls back into the engine never
  waits for a native call whose callback waits for the listener lock.
- `VlcjReplayAfterEndAdversarialTest` — VLCJ resets an ended media with a stop on its task thread (libvlc
  ignores a `play` until then): a restart made from another thread right after the end, and one made from
  inside the completion callback, both reach libvlc behind that reset.
- `VlcjRateRangeAdversarialTest` — libvlc 3 plays rates from 1/32 to 32 only: a speed below that reaches libvlc
  as 1/32, one above as 32, and one in range unchanged.
- `VlcjBoundaryAdversarialTest` — hostile inputs at the engine's edge: a NaN volume and a rate that is not finite
  and positive never reach libvlc, the playhead stays where a source of unknown length ended, and a seek target
  beyond what libvlc's microsecond conversion can hold is capped instead of wrapping.
- `VlcjResolverUnencodedUrlAdversarialTest` — a `VideoSource.Asset` whose class loader returns a `file:` URL that
  is not percent-encoded (a space, a non-ASCII character or `%` in the path) resolves to that file.
- `VlcjVideoEngineCleanerTest` — the garbage-collection safety net: an engine dropped with a source
  loaded is collected despite a native side that holds its callbacks strongly, and then releases the
  native player and the libvlc instance (once), the player always before the instance, also when
  the teardown thread lags and its own queued teardown and the Cleaner's task race for the same
  session (the loser does nothing); an engine still referenced is neither collected nor released and
  still receives events; `dispose` twice, or `release` then `dispose`, releases once. `VlcMediaResolverTest` also
  checks that resolving a jar asset 50 times adds no entry to the JDK's delete-on-exit list and
  leaves no registered or temporary copy behind (the test JVM opens `java.io` for that reflection),
  and that a copy whose delete fails stays registered for a retry.
- `VlcjVideoPlayerFactoryTest` — the player `createVlcjVideoPlayer` builds: never throws, exposes a
  frame source, touches neither discovery nor libvlc before `prepare`; without VLC, `prepare` settles
  on `Error(VlcUnavailableException)`; a seek after completion leaves the player `Paused` with VLC not
  playing; the frame source survives `unload`.
- `VlcjSeekDuringEndR5AdversarialTest` — a seek in flight while the end is reported (a model libvlc whose
  `setTime` blocks and then leaves the input ended): the player reads `Playing` at the seek's target, the
  engine restarts the ended input, and the parked seek is applied when `Playing` is reported again, for a
  target of 0 and of 1000 ms.
- `VlcjQueuedSeekAdvVBoss2Test` — a seek queued on VLCJ's task thread is the reported playhead over an older pending
  seek (tests 1-2, active); an end reported while a seek or stop still waits on that thread wins over it (tests 3-4,
  ignored as the known issue in `05-platform-notes.md`).
- `VlcjLoopWrapSeekAdvVBoss2Test` — a seek made as a looping source wraps is applied after the restart (ignored as the
  loop-wrap known issue in `05-platform-notes.md`).
- `VlcjVideoEngineWithoutVlcTest` — with a discovery that finds nothing, `load` fails with
  `VlcUnavailableException` without calling the listener; source errors are reported before VLC is
  looked for; transport, settings and getters before a load are no-ops; `release` is idempotent.
- `VlcMediaResolverTest`: files, classpath assets (in a directory and inside a jar, including the
  temporary copy, its deletion and its extension, names outside the Basic Multilingual Plane), remote URLs, the header mapping and every rejection — missing
  file, blank path, directory, missing asset, blank URL, unsupported header, header with a line
  break.
- `DisplaySizeTest`: sample aspect ratio (DVD 16:9, HDV) and quarter-turn orientation.
- `FrameConversionTest`: RV32 → opaque ARGB (padding byte ignored, buffer position ignored, pixel
  count honoured) and the volume mapping.

**Real VLC — skipped when `isVlcAvailable()` is false**, failed instead with `-Pvlc.required=true`.

`VlcjVideoEngineTest` plays the checked-in clip
`src/jvmTest/resources/video/clip-64x48-2s.mp4` (64×48, 2 s, H.264, video only, about 2 KB) and a
local HTTP server (`com.sun.net.httpserver`). It covers: load of a file and of an asset with duration
and picture size; a file VLC cannot demux and an HTTP 404 failing with `VlcPlaybackException`; the
`User-Agent` and `Referer` headers arriving at the server; cancelling a load against a server that
never answers, then loading again; frames of the right size, opaque, with an advancing playhead;
pause holding the playhead and a seek while paused; a seek before the first `start`; completion
reported exactly once with the playhead at the end; starting again after completion; a seek after
completion staying paused until `start`; looping with no completion and frames continuing across the
loop point; a speed set before playback and one changed during it, read back from libvlc (the clip
has no audio track, so libvlc has no volume to read back — the volume path is covered by the session
tests); release during playback — idempotent, no callback afterwards, frames cleared; load after
release; a new load silencing the previous source; a failed load leaving nothing playable.

The tests run with `--aout=dummy`, so they make no sound and need no audio device.

### Running the real-VLC tests

They need a VLC 3.x whose architecture matches the JDK Gradle runs tests with. When every
`VlcjVideoEngineTest` case shows as *skipped* in the test report, VLC was not loadable. On a machine
or CI job that has VLC installed on purpose, run with

```sh
./gradlew :kmptoolkit-video-player-vlcj:jvmTest -Pvlc.required=true
```

so a broken VLC setup fails the build instead of passing as a run of skips. On an Apple-silicon Mac
the usual reason for the skip is an Intel-only VLC in `/Applications` — replace it with the Apple
Silicon or Universal build. A VLC outside the standard locations can be pointed at with
`-Djna.library.path=...` on the test JVM (`tasks.withType<Test> { systemProperty(...) }` in a local,
uncommitted init script).

The clip was generated with:

```sh
ffmpeg -f lavfi -i testsrc=size=64x48:rate=10 -t 2 -c:v libx264 -preset veryslow -crf 40 \
  -pix_fmt yuv420p -movflags +faststart clip-64x48-2s.mp4
```
