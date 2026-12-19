# kmptoolkit-video-player-javafx — Platform notes

## Licence

This artifact itself is MIT, like the rest of the suite. What it links against at runtime — OpenJFX
(`javafx-base`, `javafx-graphics`, `javafx-media`) — is **GPL-2.0 with the Classpath Exception**, the
same terms as the OpenJDK class library. The exception means that linking OpenJFX into your
application does not put your application under the GPL; you still have to meet the GPL's terms for
OpenJFX itself if you redistribute it (ship its licence, offer its source — OpenJFX's source is
public). `javafx-media`'s native libraries include third-party components (a trimmed GStreamer,
LGPL), listed in OpenJFX's own legal notices.

Because OpenJFX is a `compileOnly` dependency here, neither the licence nor the jars reach an app
that does not add this artifact *and* the OpenJFX runtime itself. The core `kmptoolkit-video-player`
module has no desktop engine and no such dependency.

Not legal advice — if licensing matters to your distribution, read the licences.

## Runtime requirements

- **JDK 25 or newer.** OpenJFX 27 is compiled with `--release 25`; the suite's own `jvm` artifacts
  are compiled for an older Java level, but the OpenJFX runtime they need is not.
- **OpenJFX 27 or newer**, added by the app per OS — see
  [`02-getting-started.md`](02-getting-started.md#2-add-the-openjfx-runtime). Classifiers published
  on Maven Central: `mac`, `mac-aarch64`, `linux`, `linux-aarch64`, `win`.
- **A display.** The JavaFX toolkit needs a graphics environment even though the engine never opens
  a window. On a headless Linux server `Platform.startup` fails with *Unable to open DISPLAY*, which
  the engine reports as `RuntimeUnavailable`.
- JavaFX on the classpath (rather than the module path) logs one warning at startup,
  *"Unsupported JavaFX configuration: classes were loaded from 'unnamed module'"*. It is harmless for
  media playback and is what every Compose Desktop app sees.

## Formats

From the [OpenJFX 27 media documentation](https://openjfx.io/javadoc/27/javafx.media/javafx/scene/media/package-summary.html):

| Container | Video | Audio |
|---|---|---|
| MP4 / M4V (`.mp4`, `.m4v`) | H.264/AVC, H.265/HEVC | AAC |
| HLS (`.m3u8`: MPEG-2 TS or fMP4 segments) | H.264/AVC, H.265/HEVC (fMP4) | AAC, MP3 |
| MP3, WAV, AIFF, M4A | — (audio only) | MP3, PCM, AAC |

Protocols: `file:`, `http:`, `https:`, `jar:` (which is how a classpath `Asset` inside a jar plays). A class loader that does not percent-encode its
URLs (`File.toURL()`, plugin loaders) is repaired for `file:` and `jar:file:` alike: the jar's own URI is
encoded and the entry is encoded as a path. A name with a character outside the Basic Multilingual Plane (an emoji)
is repaired the same way: the JDK's class loader encodes it one UTF-16 surrogate at a time, which is not valid UTF-8 and
which JavaFX rejects, so the pairs are joined and the URI is encoded again as UTF-8.

Per OS, decoding is done by the platform:

- **macOS** — AVFoundation. H.264 and AAC always; HEVC on hardware/OS versions that support it.
- **Windows** — Media Foundation. HEVC depends on the HEVC codec being installed in Windows.
- **Linux** — the system's FFmpeg libraries (`libavcodec` / `libavformat`), which the app's users
  must have installed (they are on virtually every desktop distribution, but not on minimal images).
  Without them, video fails with `MediaException(MEDIA_UNSUPPORTED)`.

What an unsupported source does:

- An unknown container, or a target JavaFX can reach but cannot open (a refused connection, an HTTP
  error) — `MediaException` from `prepare`, within a few seconds (about 5 s for an HTTP 404 on
  macOS). A remote source that never answers usefully (an `https` URL whose TLS handshake fails, a
  connection reset while the clip loads) reports nothing on macOS; the engine fails that load with
  `LoadTimedOut` after 30 s. A URL JavaFX cannot parse or that has no scheme fails with
  `IllegalArgumentException`, and a protocol it does not support (for example `ftp:`) with
  `UnsupportedOperationException`, both straight away.
- A file JavaFX starts to parse but cannot decode — on macOS JavaFX may report **nothing at all**;
  the engine fails the load with `JavaFxVideoPlayerException.LoadTimedOut` after 30 s.
- For MP4 over HTTP, the `moov` atom must be at the start of the file (`-movflags +faststart`), or
  JavaFX stalls until the whole file has downloaded. The server must also honour byte ranges
  (answer a `Range` request with `206`): JavaFX on macOS asks for ranges first, and a server that
  answers with the whole file (`200`) never gets the source ready (`LoadTimedOut` after 30 s).

## CPU cost

JavaFX Media has no public "give me the decoded frame" callback. The engine therefore keeps an
off-screen `MediaView`, and on each JavaFX pulse (throttled to at most 30 per second while playing)
renders it with `Node.snapshot` into a reused `WritableImage` and copies the pixels into a new
`IntArray`. That is one scene-graph render, one GPU→CPU readback and one full-frame copy per
displayed frame, on the JavaFX application thread — on top of the decode JavaFX does anyway.

The pulse runs only while there is a picture to copy: it stops for audio-only sources (no picture,
so no per-frame cost at all) and once a paused picture has settled, and starts again on `start()`, a
seek, or a picture that appears later.

The array is new for every frame on purpose: the consumer holds the latest frame and draws it on its
own schedule, so an array handed back to the engine could be overwritten mid-draw and tear. The cost
is one short-lived allocation per displayed frame (`width × height × 4` bytes — about 3.7 MB at 720p,
8.3 MB at 1080p), which the JVM's garbage collector reclaims cheaply.

Measured on an Apple M1 Pro (10 cores), JDK 21, OpenJFX 21.0.12 (before the move to OpenJFX 27), H.264 30 fps test clips, process
CPU over 8 s of playback; "1 fps" copies one frame per second and approximates decode-only cost:

| Resolution | Copying 1 fps | Copying 30 fps | Cost of the copy |
|---|---|---|---|
| 640×360 | 11 % of a core | 24 % | ≈ 13 % of a core |
| 1280×720 | 10 % | 43 % | ≈ 33 % of a core |
| 1920×1080 | 12 % | 69 % | ≈ 57 % of a core |

These exclude the consumer's own drawing (the Compose surface turns each frame into a bitmap),
which scales with resolution too. Paused playback costs nothing: the engine copies only while
playing, and briefly after a seek.

Rule of thumb: up to 720p this engine is comfortable on any recent machine. For 1080p and above on
low-power hardware, or several players at once, prefer `kmptoolkit-video-player-vlcj`, whose
decoder writes straight into memory without a render-and-read-back step.

## Threading and the JavaFX toolkit

- **Starting the toolkit.** The first `prepare` (or `isJavaFxMediaAvailable()`) calls
  `Platform.startup` if nothing has started JavaFX yet, and tolerates an app that already did. That
  can take up to 10 s, so `prepare` does it — and resolves the source against the disk — on
  `Dispatchers.IO`, never on the thread that called it; `isJavaFxMediaAvailable()` blocks its caller, except on the JavaFX application thread, where an
  already running toolkit is confirmed at once.
  Only
  when the engine itself started the toolkit does it call `Platform.setImplicitExit(false)` — it
  never opens a window, and without that JavaFX could shut down when a window of the app's closes.
  An app that runs its own JavaFX windows keeps its own exit policy (when the engine started the toolkit, it switches
  implicit exit off once its first start completes, so an app that chooses its policy before that has it overwritten).
  Callers that were waiting meanwhile each try again in turn, so while the thread stays
  unresponsive, N concurrent first calls can take up to N x 10 s; the bound is per attempt, not per
  caller.
- **The toolkit stays up.** `release()` frees the player, not the toolkit; it is process-wide and
  shared with the rest of the app. If the app calls `Platform.exit()` (or JavaFX exits on its own
  when the app's last JavaFX window closes and implicit exit is on), players stop working and
  further transport calls are ignored; a `prepare` made after that fails with
  `RuntimeUnavailable` instead of waiting for the ready timeout. An explicit `Platform.exit()` is
  seen at once. An implicit exit and a dead JavaFX thread give OpenJFX's own API no signal, so they
  are seen through the thread (where it ends with the toolkit) or through a heartbeat block that the
  JavaFX thread has not run for 2 s. Silence counts only while an implicit exit is possible at all
  (implicit exit on; never when the engine started the toolkit, since it switches implicit exit
  off; when an interrupted first start is retried, only when the retry is made off the JavaFX thread), and never while the
  JavaFX thread is running the engine's own work, such as building a
  player on a cold start. A thread kept busy for 2 s by the app's own work while implicit exit is on
  is still taken for an exited one until it answers: that load fails with `RuntimeUnavailable`,
  which is not remembered, and the next load works. The first call or load after such an exit therefore takes up to
  2 s to fail, later ones fail at once, and a thread that was only stalled and then recovers counts
  as running again. A load in flight when the toolkit ends fails within about 2 s as well. Where
  JavaFX is hosted on a thread that outlives it (inside Swing or SWT), the heartbeat, with implicit exit on, is the only
  signal.
  Because of that the JVM does not end on its own when `main` returns: while the toolkit runs, JavaFX keeps a thread of
  its own (`JavaFX-KeepAlive`) that is not a daemon, and when the engine started the toolkit it also turned implicit exit
  off. End such a program with `Platform.exit()` or `exitProcess(...)`. Compose Desktop's `application { }` already exits
  the process when its last window closes (its default).
  Measured on Windows (OpenJFX 27.0.1, JDK 25): the same program ended on its own about 2 s after `main` returned, so there it needs no
  `Platform.exit()`; do not rely on that, and end the program explicitly everywhere.
- **Where work happens.** Every `MediaPlayer` call runs on the JavaFX application thread, in the
  order the calls were made from whichever threads made them (a call made on that thread runs at
  once only when nothing queued from another thread is still waiting to run); the position, duration and buffered position the core module polls are cached there, so polling never
  blocks. Opening a source (`new Media(uri)`, which may block on the network) runs on
  `Dispatchers.IO`. A seek still queued behind a newer seek is skipped, because the newer one
  decides the position.
- **Where events come from.** State callbacks and frames are produced on the JavaFX application
  thread; the core module's flows make that invisible to collectors.

## Known issue: part of a load cannot be abandoned

`load` resolves the source (the class loader for an `Asset`, the file system for a `File`), starts the toolkit the first
time and probes the media on `Dispatchers.IO`, in blocks that cancellation does not leave: a cancelled load, or the
player's load timeout, ends only when they return. The toolkit start is bounded by its own start timeout (about 10 s); a
class loader or file system that hangs has no bound and holds a thread of `Dispatchers.IO`. The JavaFX **audio** player
asks the application's class loader before this, in a lookup it can abandon, so only the other steps apply there.

## Behaviour notes

- **Start-up latency.** On macOS, JavaFX takes up to about a second after `play()` before the
  position starts moving; the position simply stays put briefly.
- **Seeking** snaps to the nearest key frame JavaFX chooses and may land a little before the
  requested position. The position reports the requested one as soon as `seekTo` returns and keeps
  it until the seek has reached the JavaFX application thread: a playhead reading JavaFX took before
  the seek, but delivered after it because that thread was busy, never puts the old position back.
  JavaFX then seeks asynchronously, so the one reading after that — about 100 ms later — can still
  show the old playhead before the new one arrives. A `pause()` followed by `play()` is not a seek: the
  clip resumes from exactly where it was paused, at any speed (see "Playback speed" below).
- **Looping** (`RepeatMode.One`) uses JavaFX's own `cycleCount = INDEFINITE`, so JavaFX restarts
  the source itself, and `Completed` is never reported while it is on. `RepeatMode.One` switched on in the
  instant a clip ends, after JavaFX has already decided to end it, does not make JavaFX restart it: the engine
  reports the end, and the player, which is in `RepeatMode.One` by then, starts the clip over from the start at
  once, so the state stays `Playing` and the clip loops from then on (the vlcj engine restarts the clip itself in
  that case; the result is the same).
- **End of media.** JavaFX leaves its own status at `PLAYING` when the last cycle ends; the engine
  pauses it there, so a seek from `Completed` stays `Paused` — in the state and in JavaFX — until
  `play()`. A `stop()` or a `seekTo()` that lands in the instant between JavaFX reaching the end of the clip and
  delivering that end to the engine (one FX-thread task) can still be followed by `Completed` after the call has
  returned; a `play()` from there starts at the beginning. 5.0.0 does not change this.
- **Open files after release.** JavaFX gives a `Media` no way to be closed: the file or connection
  it opened stays open after `release()` until the garbage collector reclaims it. Under the usual
  descriptor limits this matters only for an app that loads thousands of sources between two
  collections.
- **Playback speed.** On macOS, `MediaPlayer.play()` and the start of the next cycle of a looping
  source begin at normal speed whatever rate JavaFX holds, so a speed set while paused, or one set
  before a loop wraps, would be lost. The freeze windows below, and the normal-speed start of `play()`, were measured on macOS; the
  engine applies the same rules on Windows and Linux. On a decoder that honours the rate
  property at `play()`, the away-and-back that gives a speed is a short dip to normal speed, and the first moments after
  a loop wrap play at normal speed although the decoder could keep the speed. A rate change right after a plain `play()` can freeze the playhead
  for good (about one resume in four in the measurements), while one right after a native seek followed by
  `play()`, before the native player reports playing, can freeze it too: on the machine measured for 7.0.0, a speed set
  while paused (or before load), then `seekTo(0)` and `play()`, left the player `Playing` with the playhead at 0 in
  about one play in five (13 of 60 and 11 of 60 probe trials); a `seekTo` of the current position recovers it in about
  a second (see "Known issue: a speed set while paused can leave the playhead at 0 on macOS"). One right after a native
  seek on a player that is already playing can freeze it too (both below), and one after the playhead had moved on
  for a while did not in any run. A second change soon after one on a playing player can freeze it as well (a bare
  `MediaPlayer`, 5 to 300 ms apart, in up to half of the runs; none 400 or 500 ms apart), so a speed given within 450 ms of
  the last change is held until that time has passed, and the newest one wins; where the playhead has not yet moved about
  200 ms since the last `play()`, seek, wrap or stall, it also waits for that movement.
  A native seek is no cure for a resume
  that was paused part-way through a key-frame interval, though: it lands on the key frame at or before
  the position, so the clip would resume from there. So the engine gives the speed to a resume in one of
  two ways. When a native seek is already pending (the caller's own `seekTo`, or the restart after the
  source ended), made since the clip last played: a `seekTo` the clip has played on from before a
  `pause()` is no longer pending, it issues `play()` and gives the speed right after it, as one
  away-and-back; the shared player gives a speed it changed meanwhile only after `start()`, and a speed that follows `start()`
  immediately replaces the one `start()` was about to give, whichever thread made the calls (on the FX
  thread, where `start()` runs at once and the next call queues, the pending speed is given two FX tasks
  later, so the speed that follows still gets in front of it and the native player sees one away-and-back,
  not three rate changes next to `play()`); the same holds when the playhead stands within about 100 ms of
  the start (the first play, a replay, but not a resume of a looping clip from the point where its loop restarted, with no seek since, below), where a seek to it moves nothing visible, but only while the native
  player has not started playing: a speed that arrives after its status has turned `PLAYING` (a speed changed
  shortly after a play near the start of a clip, within about 600 ms) is given as for a resume with no seek
  pending, below, instead, because a seek followed at once by a rate change on a started decoder can freeze the playhead, so that
  speed takes effect after about 200 ms of playback. When no seek is pending
  and the playhead is further on, or a looping clip is paused where its loop restarted, with no seek since, however long ago (the native playhead stands
  at the start where JavaFX's own restart seek put it, and a seek of the engine's own on that state, with the rate change after it, held the macOS playhead still in about one resume in ten), a resume at a speed other than 1
  (including a speed that arrives within about 600 ms of a plain `play()`, also at a loop restart: it was changed while paused or
  ready, or right after a play) plays from exactly where it was paused with no native seek, and the speed
  is given as one away-and-back once the playhead has moved about 200 ms at normal speed (counted only as far as
  the clock allows: the first reported time after a resume can be stale, and a tick that runs ahead of the clock (or
  behind its anchor) restarts the count; the speed is given on a tick of the playhead, so a little later. Uneven
  reports from a player that plays on cannot restart it forever: from about a second after the first report, a playhead
  that has gone 200 ms forward over half a second, in at least three steps and no faster than the clock allows, gets
  the speed too; a single jump does not make that half second count). For that
  time the playhead advances at normal speed, then the reported time catches up; right after the speed is given, the
  reported time stood still for about a quarter of a second (0.24 to 0.32 s, estimated from the 2x line after it) in
  all 14 resumes of the probe run before it advanced at the new speed (macOS), and the reported time right after a pause can lag the decoder by about 0.4 to 0.55 s (421 to 538 ms in two probe runs); a pause
  meanwhile keeps the speed for the next start, and a seek meanwhile restarts the wait. The clock bound has a limit on
  macOS, where the decoder runs at normal speed until the speed is given while the bound allows the held speed: a
  stale reading that lags by L ms is recognised only if the fresh one follows within (L - 50) / (speed - 1) ms (for the
  lags of 421 to 538 ms measured in two probe runs: about 371 to 488 ms at speed 2, 124 to 163 ms at speed 4, 53 to 70 ms at speed 8); a later fresh reading counts as
  playback and the speed is given before 200 ms of playback. The fresh reading followed the stale one within 1 to 22 ms in the probe
  runs, well inside that limit at every speed (one resume in fourteen had no stale reading).
  A `play()` that follows a rate written while the player was not playing within about 200 ms waits for the rest of
  those 200 ms on every resume path but one (a `play()` right next to a rate write froze the playhead at a speed of 8
  in the measurements). The exception is a `play()` from within about 100 ms of the start of the clip, at a speed other
  than 1 and with no seek pending, that is not a resume from the point where a loop restarted: it first seeks to where it stands and plays at once, because a native seek after the
  write clears the gap. Such a write is a `setPlaybackSpeed()` on a paused player, the held speed that a `pause()` or
  the end of a clip writes, or a speed that a `pause()` overtook before it was given, or the return to normal speed at a loop wrap that JavaFX delivers after a `pause()`, also when a later `play()` is still
  waiting; a waiting `play()` checks the gap again when its wait ends, so such a write pushes it to 200 ms after the write. So a `setPlaybackSpeed()`
  immediately followed by `play()` starts up to 200 ms late, except a play near the start (and not just after a loop wrap). A play that
  comes 100 ms or more after a seek is a plain play for the speed: a bare `MediaPlayer` that was given a speed within 150 ms of such a play
  stood at the seek target in 3 to 9 of 16 runs, and never when it was given 250 ms or more after it. The engine gives that speed 300 ms
  after the play (before the picture starts to move, about 800 ms after it), or, for a speed that arrives right after the play, 300 ms after that call. A speed given while
  that `play()` waits is held and given after the play (as a settle, about 200 ms of playback later on the plain path),
  never written in front of it; a second `play()` meanwhile does nothing (the first one plays once, at the end of the
  wait), a `seekTo()` meanwhile does not shorten the wait, and a `pause()` or the end of the clip meanwhile cancels it
  (a speed held for it is kept for the next `play()`); if a looping clip wraps meanwhile, the held speed is given as
  after any wrap, once the playhead has moved about 200 ms (a held speed of 1 at the wrap itself, as the property then
  goes back to normal at once). The held speed of a
  `pause()` or of the end of a clip is written after the native pause, never on the decoder that still runs, so it is
  a write on a player that is not playing and the next `play()` waits out its 200 ms too.
  After a loop wrap the speed is given again as one change once the playhead has wrapped and moved about
  200 ms (counted the same way), and no sooner than 300 ms after a seek made meanwhile (a rate change within about 100 ms of a
  native seek can freeze the playhead too); the reported time of a loop's second cycle can hold still for
  about 300 ms and then catch up.
  Those 200 ms are measured on ticks of the reported time, and the first tick of the new cycle comes only after that
  hold, so the speed returns about 0.55 s after the wrap on an idle machine and later on a busy one (up to about 1.2 s
  in the load measurements); meanwhile the clip plays at normal speed, and the speed is never lost for a clip whose cycle
  outlasts that wait (one exception, a seek made right as the clip wraps, is described under "Known issue: a seek made as
  a looping clip wraps can be undone"). A looping clip shorter than about 0.6 s of media wraps again before the speed returns, so every cycle
  after the first plays at normal speed, on every platform (the engine puts the rate back to normal at each wrap); between
  about 0.6 and 1 s the speed returns late in each cycle. For such a clip, encode it at the speed you need or loop a longer
  clip.
  A speed given to a playing clip within about 300 ms of a seek (`seekTo()`, `seekForward()`/`seekBackward()` or
  `replay()` while playing, a `stop()` followed by `play()`, playing a completed clip, or the wrap of a looping clip,
  which restarts with a native seek) is not written at once,
  because on macOS that can leave the player `Playing` with its playhead standing at the seek position for good;
  this also holds for a speed given soon after a resume (or a first play) and then a seek.
  On every platform the native player keeps its old speed until 300 ms after the seek and until the playhead has
  then moved about 200 ms of media (counted as for a resume: a reading that runs ahead of the clock or steps back
  restarts the count), and then takes the new one.
  In earlier probe runs on macOS, a speed written right after the engine's own seek to the start (the first play at a
  speed, or a resume within about 100 ms of the start, not a resume of a looping clip paused where its loop restarted, which takes no seek since 5.0.0) left the playhead standing still once in 120 rounds, and
  not in 40 first plays of a fresh clip or in 120 resumes after a seek; before the native player reports playing,
  the engine still gives that speed at once (a speed after that is held as described above),
  because holding it back would play the start of every such play at normal speed for half a second or more.
  This is not changed by 5.0.0. The 7.0.0 measurement of a speed set while paused or before load, then `seekTo(0)` and
  `play()`, found the hold about one play in five, not once in 120 (see "Known issue: a speed set while paused can
  leave the playhead at 0 on macOS").
  A rate that is not finite and positive, or a NaN volume, is ignored at the engine (the player never
  passes one). Any other speed is handed to JavaFX unchanged; JavaFX documents playback rates from 0 to 8, so give the player a `playbackSpeedRange` within 8x if it plays through this engine.
- **Buffering** is reported from JavaFX's `STALLED` status; the buffered position comes from
  `bufferProgressTime`, which is meaningful for progressive HTTP sources (for a local file expect it
  to cover the whole duration).
- **Picture size** is the size JavaFX reports for the media (`Media.width` / `height`).

## Windows: a player paused at its end stops responding

On Windows, OpenJFX leaves the status of a `MediaPlayer` at `PLAYING` when the media ends, and a `pause()` made at
that point is not applied: a video source then ignores every later `seek()` and `play()` until it is disposed
(measured with a bare `MediaPlayer`, OpenJFX 27, H.264 with AAC). The engine therefore leaves the ended player
unpaused on Windows, seeks and pauses at the first seek from the end, and gives the position once more before the
next play (without it a video resumes at its end). Nothing changes for the
caller: the state is `Completed`, then `Paused` at the sought position.

## Windows: H.264 loads that fail at random

On Windows, OpenJFX decodes H.264 through DirectShow and the decoder Microsoft ships (`msmpeg2vdec`). Now and then that
decoder gives no picture for a whole stream, and the load fails with a `MediaException` whose message names
`ERROR_MEDIA_INVALID`, for a file that is perfectly good. It was measured with a bare `MediaPlayer` and no code of this
library (OpenJFX 27, JDK 25): about 0.5 % of the loads of a fresh process fail, and 1 to 7 % in a process that loads many
videos, in bursts of consecutive failures that last from a few milliseconds to several seconds and then clear on their own.
It does not depend on the clip (every H.264 profile and size fails; AAC-only media never does), on the screen or the
session (no Direct3D or GPU module is loaded), on garbage collection or on the pacing of the loads.

The engine therefore builds the player again, on Windows only and only for that error reported by the player before it
is ready: the failed player is disposed, the source is probed again (a fresh `Media`) and a fresh `MediaPlayer` is built,
until the load is ready or 3 seconds have passed since it began (and always within the 30 second ready timeout). The
first two retries follow at once, every later attempt after a pause of 50 ms. The caller sees one `prepare()`; the speed,
volume and looping given before it are in force on the player that loads. A failure after the player was ready is never
retried, and nor is any other error, or any error on macOS or Linux.

The price: a file that really cannot be decoded (for example a corrupt H.264 stream) reports its `ERROR_MEDIA_INVALID`
about 3 seconds later on Windows than elsewhere. When the 3 seconds are spent the last error is thrown unchanged, with the
number of attempts added as a suppressed exception of its root cause.

What stays: a burst longer than the budget still fails the load, as it would for a user who retries by hand. Nothing in
this library can bound a burst, so an app that must load video on Windows without ever seeing this error should retry
`prepare()` itself after a failed one. The defect is in the native stack below the JavaFX API and is not fixed by a
newer OpenJFX as far as 27.0.1.

## Known issue: on Windows a load can stall, or the playhead can jump to the end after play()

Also measured on Windows with a bare `MediaPlayer` and no code of this library (OpenJFX 27.0.1): after `play()` on a
ready player the playhead now and then reads the end of the clip within a few tens of milliseconds (49 of 600 loads of a
3 s clip; 25 of 300 after a seek and `play()`), and a network load whose last bytes are withheld can end neither ready nor
failed (3 of 25 loads in 8 s; the engine's ready timeout ends such a load). The defect is below the JavaFX API.
Because of it, and of the macOS crash below, this module's own tests of real video run only on demand
(`06-testing.md`).

## Known issue: a seek made as a looping clip wraps can be undone

Every call reaches JavaFX through the FX application thread. A seek or `stop()` made while the end of a clip that does not
loop is waiting on that thread wins: the end is dropped and playback goes on from the target.

A looping clip (`RepeatMode.One`) does not end, so there the same timing shows differently. A seek made in the moment before
JavaFX restarts the next cycle, while that restart is already waiting on the FX thread, is undone by it: playback goes on
from the start of the clip, the progress bar, which showed the seek's target, goes back to the start, and no completion is
reported. A new seek works as usual.

`kmptoolkit-audio-player-javafx` plays through this engine and has the same limit. A fix is planned for a later release.

## Known issue: releasing a video player on macOS can crash the JVM

OpenJFX's macOS media backend (`AVFMediaPlayer`) gives every player that has a video track its own
CoreVideo display link. The display link is started from a media callback without any guard against
the player being disposed, while `dispose()` stops and frees it. When a player is released at the
moment its display link starts, the JVM can die with a native crash inside `CoreVideo`
(`CVHWTime::reset`, `CVDisplayLink::runIOThread`; the JVM writes an `hs_err` file and exits with status 137 in
the test build), or, when a media callback starts the display link after the player was disposed, as an
`EXC_BREAKPOINT` (SIGTRAP) in `CVDisplayLinkStart` (`CFGetTypeID`): the JVM then exits with status 133 and
writes no `hs_err` file, only a macOS crash report. The fault is inside OpenJFX, not in this library,
and it cannot be caught from Java.

`VideoPlayer.release()`, and `prepare()` with a new source, dispose the JavaFX player straight away, so an
app can reach the window when it releases or replaces a *video* source right after `play()`, `seekTo()` or
a resume from a long pause, or cancels a load while the player is still preparing. The probability is
low in normal use and real for rapid switching (playlists, scrubbing thumbnails). Audio-only sources
have no display link and are not affected.

Until OpenJFX fixes it (the report to OpenJFX is pending), avoid releasing or replacing video
players in quick succession on macOS: let a started player run for a moment, and debounce rapid
source switches before they reach the engine.

The tests of this module that decode or release real video run only on demand (`06-testing.md`).

## Known issue: a speed set while paused can leave the playhead at 0 on macOS

On the machine measured for 7.0.0, a speed set while paused (or before load), then `seekTo(0)` and `play()`, left
the player `Playing` with the playhead at 0 in about one play in five (13 of 60 and 11 of 60 probe trials); a
`seekTo` of the current position recovers it in about a second.

Fixed in 8.0.0 for the engine: the cause is a rate change inside the freeze window of a `play()` that comes 100 ms or more after
its seek (a bare `MediaPlayer` given a speed within 150 ms of such a play stood at the seek target in 3 to 9 of 16 runs, and
never when it was given 250 ms or more after the play). The engine now gives that speed 300 ms after the play (0 of 14
through the engine, where the same sequence stood in 12 of 25 before). A `seekTo` of the current position still recovers a
player that an app drives to this state by other means.

## Windows: freeing a player on a stalled network source

On Windows `MediaPlayer.dispose()` of a player whose network source is still being read, with a body that stopped
arriving, returns only when the connection ends (23 s in the probe, whether called on the toolkit thread or on another).
The engine frees a player whose load gave up (it never became ready) on a thread of its own, so the toolkit thread, which
the application shares, is not held meanwhile; a player that had become ready is freed in place, as it must be: a free that
runs beside the tasks OpenJFX still has queued on the toolkit thread for it ends in a `NullPointerException` there. A ready player
on a source that stalls afterwards can therefore still hold the toolkit thread when it is released. The thread is a daemon and stays until the connection ends; macOS and Linux free the player inline.

## A source that cannot be opened is reported twice

OpenJFX reports a source it cannot open (a refused connection, say) through the media, with the specific error
(`MEDIA_INACCESSIBLE`), and through the player, with the generic `MediaException` of type `UNKNOWN` ("Could not create
player!"), in no fixed order; on Windows the generic one came first in about one load of twenty. A load that fails with the
generic error while the media has said nothing waits 300 ms for the specific one and fails with it when it comes; when it
does not come, the load fails with the generic error 300 ms later than it would have. Every other error fails the load at once.
