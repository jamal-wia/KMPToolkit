# kmptoolkit-audio-player — Platform notes

What differs between Android, iOS and the desktop engines, and what the consuming app has to declare.

## Permissions — the library declares none

`kmptoolkit-audio-player`'s `AndroidManifest.xml` contains a `namespace` and nothing else. No
permission is manifest-merged into your app by adding this dependency, deliberately: a permission
that appears in a consumer's manifest without them asking is a permission they have to justify in a
Play Store listing.

Local playback (`Asset`, `File`) needs no permission at all on either phone platform. On desktop no permission
model exists for this library to declare; see [Desktop](#desktop) for the macOS prompts the OS itself shows.

| What you want to do | Android | iOS |
|---|---|---|
| Play a bundled asset or a local file | nothing | nothing |
| Stream over HTTPS | `android.permission.INTERNET` | nothing |
| Stream over cleartext `http://` | `INTERNET` + a network-security config (below) | an `NSAppTransportSecurity` exception |
| Keep playing with the screen off | a foreground service — out of scope, see [`01-overview.md`](01-overview.md) | the `audio` background mode |

`INTERNET` is a normal (install-time) permission — declare it in your own manifest, no runtime
request needed:

```xml
<uses-permission android:name="android.permission.INTERNET" />
```

Nothing here records, so `RECORD_AUDIO` and `NSMicrophoneUsageDescription` are not involved.

## Cleartext HTTP

Android and iOS block plain `http://` by default (the desktop engines allow it, see [Desktop](#desktop)), and the failure looks like a load error rather than
a policy message: `PlayerState.Error` with an `IOException` on Android, a failed `AVPlayerItem` on
iOS.

Android — declare the host in a network-security config:

```xml
<!-- res/xml/network_security_config.xml -->
<network-security-config>
    <domain-config cleartextTrafficPermitted="true">
        <domain includeSubdomains="true">audio.internal.example</domain>
    </domain-config>
</network-security-config>
```

iOS — an `NSAppTransportSecurity` exception in `Info.plist`, scoped to the host.

Prefer fixing the URL. Both platforms treat a blanket cleartext opt-in as a review-time smell.

## Android

**Engine:** `android.media.MediaPlayer`. Not Media3/ExoPlayer — see
[`01-overview.md`](01-overview.md#what-this-is-not).

**Assets** resolve through `AssetManager.openFd(path)`, so `AudioSource.Asset("sounds/chime.mp3")`
means `src/main/assets/sounds/chime.mp3`. The file must be stored uncompressed for a file descriptor
to be openable — audio formats already are, so this only bites for something like a `.wav` inside a
zip.

**Seek range.** `MediaPlayer.seekTo` takes an `Int`, so the engine saturates the target to `0..Int.MAX_VALUE` rather than truncating it: a skip past the end of a source whose length is not known yet asks for the platform's own far end, never a wrapped-around earlier position. The iOS engine saturates to the same ceiling before building its `CMTime`.

**Threading.** The `MediaPlayer` is created on `Dispatchers.IO`, which does blocking `setDataSource`
work off the main thread and — because that thread has no `Looper` — makes the platform deliver its
callbacks on the main looper. That is why the module needs no main dispatcher and therefore no
`kotlinx-coroutines-android` dependency. The native teardown of a released `MediaPlayer` runs there too.

**Getters.** `durationMs()` and `positionMs()` read the `MediaPlayer` in place on the caller's thread (its `getDuration`/`getCurrentPosition` are safe from any thread); they never wait for a load or a release, and they follow a length the platform learns or refines after the load.

**A late error** — one `MediaPlayer` reports right after it reported prepared, before `prepare`
publishes `Ready` — is no longer lost: the engine forwards it to the player as a playback failure, and
the player lets `Error` win over a `Ready` that was about to be published.

**A late callback of a replaced source** — the platform reads a `MediaPlayer`'s listener on the main
looper while a new `load` or `release` clears it on another thread, so a completion or error of the
previous source's `MediaPlayer` can still arrive after the engine let go of it. The engine fences every
steady-state callback by the handle that raised it and drops one from a player that is no longer its
current one, so it can neither complete nor fail the source that replaced it. The iOS engine fences by
session identity instead: every load builds a session of its own, `release()` swaps the current session out first, and
every callback (a monitor tick or a notification) checks on the main thread, under the engine's callback lock, that its
session is still the current one before it calls the listener.

**An end superseded by a seek** — `MediaPlayer` delivers its completion on the main looper, so one raised just before
a `seekTo` can arrive after the call returned. From a `seekTo` away from the end until the platform confirms it
(`OnSeekCompleteListener`), the engine does not report a completion. If playback was asked for (`start` with no
`pause` since), the engine starts the `MediaPlayer` again at the last rate `setSpeed` asked for, and playback goes on
from the seek target. A `seekTo` made on another thread while the engine is already reporting an end, which runs on the
main looper, does not supersede that end: the engine decides about an end and then calls the listener, and no method but
`release()` waits for a listener call. A seek made on the main looper, or before that decision, is never affected.
None of these supersede an end:
- a seek to or past the end;
- any seek in a source of unknown length;
- a seek the platform refuses (it leaves an earlier accepted seek in effect).

This rests on the platform's documented behaviour, which has not been observed on a device:
- callbacks arrive on the main looper in the order they were posted;
- the platform raises one completion each time it reaches the end;
- it confirms every seek it accepts, once;
- it refuses a seek by throwing.

Against a platform that breaks one of these, the engine still never reports after `release()`, never frees a player
twice and never stops reporting ends. Each such break costs at most one end, either lost or reported over a seek. Three
such cases are known:
- a seek the platform accepts but never confirms costs the next end once;
- when two seeks overlap, the earlier seek's confirmation can arrive after the later seek was recorded, so an end the
  later seek superseded can still be reported (a real end is never lost this way);
- a platform that delivers one end twice, both before a seek was recorded, can have the second reported over
  that seek.

**Playback speed** is applied via `PlaybackParams`, available since API 23. The module's `minSdk` is 24, so there is no
fallback path. The rate is pushed only while playing: assigning `playbackParams` to a paused `MediaPlayer` starts
playback on several API levels. A rate inside the configured range that the device's `PlaybackParams` refuses is
ignored (playback keeps its previous rate) and `playbackSpeedFlow` still reports the requested value. The engine
remembers the rate it was last asked for and applies it when it starts the `MediaPlayer` itself after a superseded end.

**A load that throws publishes nothing.** Whatever makes `load` throw, including a platform that refuses one of the
setters applied after the wait (listeners, volume, looping), frees the `MediaPlayer` it created and leaves no handle live. A cancellation
that lands while those setters run counts too: `load` ends with it and the source is released. Of a load's platform
calls, only the open (`MediaPlayer()`, `setDataSource`) and the native free run where a cancelled load does not wait for
them, because they are the ones that can block. The listener installs, `prepareAsync` (which only starts the
preparation) and the volume and looping setters run on the load's own thread, as `start()`, `pause()` and the setters
do. A cancellation that lands during one of them takes effect as soon as it returns. The engine does not defend against
one of these calls stalling, because none is documented to block.

**Buffering** is reported through `isBufferingFlow` from `MediaPlayer`'s `MEDIA_INFO_BUFFERING_START` and
`MEDIA_INFO_BUFFERING_END` info events, only for the `MediaPlayer` that is current; one that starts while the source is
still preparing is held and published when the load settles.

**A blocked `setDataSource`** (a dead network route) is abandoned on cancellation or timeout: the call itself cannot be
interrupted, so one thread and the `MediaPlayer` stay alive until the platform returns, and then the handle is
released. The load itself returns at once, so `loadTimeout` bounds the open phase as well. The thread comes from a
view of `Dispatchers.IO` with its own parallelism limit (512), not from the shared 64-thread budget, so abandoned opens
neither delay the next load nor starve the app's other IO. A very large number of loads against an unroutable host can
still pile up threads until the platform's own connect timeouts, and past 512 parked opens or native frees (they share the same view) a new open or free waits; a load that is cancelled, released or superseded while its open waits in that queue starts no platform work when its turn comes (no `MediaPlayer` is created, nothing is opened). `release()` also ends
a load that is waiting for the platform to prepare, and the engine never calls the listener after `release()` returns.
A `release()` that lands after the platform reported prepared but before the waiting `load` resumed also ends that load with a `CancellationException`: `load` never returns normally for a source `release()` already freed (checked last, after the settings and the steady listeners are installed; a `release()` that lands after that check is ordered after the load, like any later call). A `release()` that lands before the load has registered its wait (the open already published the handle, the load coroutine has not run yet) is found by the load itself: it registers its wait and checks the cell in one step under the callback lock, ends with a `CancellationException` and never calls `prepareAsync` on the freed handle. A platform that throws any `RuntimeException` while `release()` detaches the listeners or frees the handle still has its handle freed (an `Error` out of a listener setter reaches the caller of `release()`, but only after the free is scheduled), and so does a dispatcher that refuses or fails the free task: the handle is freed exactly once whatever the view does, and a load whose open the view refuses fails (with a `RejectedExecutionException` for a rejecting executor) instead of waiting for ever, and that exception never replaces the failure a load is reporting. A load whose coroutine is already cancelled when it starts releases the previous source and starts no platform open. `release()` takes the `MediaPlayer` out of service in place (nothing is reported for it from then on) and runs the native `MediaPlayer.release()` on the engine's own IO thread, because that call can block (a network prepare in flight, a stalled stream). So `AudioPlayer.unload()`, `release()` and a `prepare` that replaces a loaded source never wait for it, and a load that is cancelled, times out or fails returns at once. The handle is freed exactly once, a moment after the call returns. A volume or looping setting the platform refuses with an `IllegalStateException` is swallowed on its own: the other setting is still applied to the loaded source. A second platform error while a load is already failing is part of that failure (thrown from `load`) and is not reported to the listener. A `release()` that lands anywhere in a load, also between the wait for the platform and the call that starts the preparation, ends that load with a cancellation without another call on the freed handle; a dispatcher that refuses or fails a task of the engine cannot leave work behind, and a native free that dies with an `Error` cannot leave a load waiting.

**Volume and looping** use `MediaPlayer.setVolume(v, v)`, applied again after each load, and `isLooping`; while
looping the platform reports no completion. A `setVolume` or `setLooping` call that lands while a load is applying the previous value wins: the engine applies again until the platform has the latest request. `setListener` replaces the previous listener even when the new one is `equals` to it, and never calls the listener's `equals` or `hashCode`.

**Audio focus is not requested.** Playing while another app plays music results in both being
audible. Request focus with `AudioManager` in the app if you need ducking or pausing — it is a
policy decision about the whole app, not about one player.

**Errors** arrive as `IOException` carrying the platform's `what`/`extra` codes; `MediaPlayer`
exposes no richer detail.

## iOS

**Engine:** `AVFoundation.AVPlayer`, one `AVPlayerItem` per prepared source.

**A blank `AudioSource.File` path** never reaches the engine: `NSURL.fileURLWithPath("")` raises an
Objective-C exception that Kotlin/Native cannot catch, so the player refuses it with
`Error(IllegalArgumentException)` on both platforms.

**Assets** resolve through `NSBundle.URLForResource(name:withExtension:subdirectory:)`, so the
extension in the path matters — `AudioSource.Asset("chime.mp3")` looks up `chime` with extension
`mp3`. A path whose file name has no name or no extension (`""`, `".mp3"`, `"chime"`, `"chime.mp3."`, `"sounds/"`)
names no asset and is refused with an `IllegalArgumentException`. The lookup tries the bundle root first, then each entry of `assetSubdirectories` in order:

```kotlin
// Compose Multiplatform puts resources under compose-resources/
val player: AudioPlayer = createAudioPlayer(assetSubdirectories = listOf("compose-resources"))
```

The default is the main bundle and no subdirectories. The donor implementation hardcoded the
`compose-resources` fallback; this library will not guess at a resource layout on your behalf.

**The audio session** is the one piece of process-wide state involved. With
`managesAudioSession = true` (the default), a player holds the shared `AVAudioSession` for playback
from the first `play()` until the source is released (`unload()`, `release()`, or a load that fails or is
cancelled), through the coordinator the suite's recorder and video player share. Alone, that sets
`AVAudioSessionCategoryPlayback` and activates the session, which is what makes audio play with the
ringer switch silenced. It does not by itself keep audio going once the app is in the background or
the screen locks — that needs the `audio` background mode, below.

A `prepare` claims nothing (since 8.0.0), so a file loads, with its duration, during a phone call, and other apps keep
playing until `play()`. Every `play()` activates the session again. A session the system refuses then leaves the source
loaded: the state goes back to `Paused` and `playRefusalFlow` carries a `PlaybackRefusedException` with the system's
error domain and code. Call `play()` again when the call has ended. A file that cannot be loaded is `PlayerState.Error`.

While a recorder of the suite holds the input, a play leaves the category at `PlayAndRecord`, so it
cannot take the input away from the recording. When the last hold of the process is given back, the
category, mode and options found before the first one are restored.

**Music of other apps (8.0.0).** Activating the session stops the audio of other apps. Once the last holder of the suite
lets go, the session is deactivated with `notifyOthersOnDeactivation` and they are told that they may go on. Do not
deactivate the session yourself while the library manages it: the app cannot see the other holders, and deactivating
under a recording stops it. What decides it:

| Situation | Other apps are told to go on |
|---|---|
| A player alone, `resumeOtherApps = true` (default) | when it is unloaded or released |
| A player alone, `resumeOtherApps = false` | no |
| A recording, then playback with a player still loaded | when that player is unloaded or released |
| A recording alone | when it ends |
| Any holder that asked for others to stay stopped (`resumeOtherApps = false`, `OtherAppsAudio.STOP`) | no, unless another holder paused or lowered them and wants them back, as a recording with `PAUSE` (its default) or `DUCK` does |
| Only holders that mix with others (`OtherAppsAudio.MIX`), or only the video player | never deactivated |

**In the background** the last player to let go leaves the session active, and other apps are told when the app comes
back to the foreground (a recording, and a holder that paused or ducked them, let go at once). That is when this app
is next opened, which can be long after playback ended, and the other app may start playing at that moment. iOS lets an
app activate a session in the background only if it is the Now Playing app, so this keeps a playlist that unloads between
items going. For the same reason a `play()` from the background of a source that was only prepared can be refused unless
the app is the Now Playing app (`MPNowPlayingInfoCenter` and remote commands). An app extension counts as in the
foreground.

A pause or the end of a track keeps the hold: call `unload()` when the music of others should return. A `prepare` that
replaces a loaded source keeps the hold, so nothing is heard between two tracks. Deactivating also stops audio the app
plays on its own outside the suite. Such an app passes `managesAudioSession = false` to its players and recorder:
`resumeOtherApps = false` only keeps the player from asking, and a recording with `PAUSE` or `DUCK` still does.
Whether the other app really resumes is up to that app.

Activating a session is synchronous and can take about a second on a Bluetooth hands-free route. A `play()` does it on
the main thread, and waits there while a recorder of the suite is activating one. Deactivating, on the `unload()` or
`release()` that lets the last hold go, runs on the main thread too.

The coordinator sees only the suite's own modules. An app that runs its own `AVAudioEngine`,
recorder or other audio next to a player passes `managesAudioSession = false` and owns the session,
otherwise a play still switches the category under it:

```kotlin
val player: AudioPlayer = createAudioPlayer(managesAudioSession = false)
```

**Interruptions are not observed by the library, and the system acts on them.** A phone call or a Siri
invocation makes the system pause playback of the audio session, while the player's state may still read
`Playing`: the library does not see the interruption and reports nothing. A route change (headphones unplugged) is
not observed either. An app that cares observes `AVAudioSession.interruptionNotification` itself, and calls
`pause()` and `play()` to bring the state and the platform back in line.

**Background playback** additionally needs the `audio` background mode in `Info.plist`. The library
does not set it, and setting it without genuinely playing in the background is an App Store
rejection.

**`AVPlayer` is touched only on the main thread.** Every call that reaches it (`start`, `pause`, `seekTo`, the
speed, volume and looping settings, and the teardown) is dispatched to main in order, getters answer from cached
values, and `release()` never waits for the main thread (only for a listener call already running there, which returns at once). Before 7.0.0 some of them ran on the caller's thread, which AVFoundation does
not document as safe. A `seekTo` is remembered as the playhead at once, so a position read right after it never
shows the old one. While the length is known, the position read from the item's clock is never past it: that clock can
run a moment beyond the end before playback stops.

**Threading.** The player's polling coroutine runs on `Dispatchers.Main` by default (4.0.0; it was
`Dispatchers.Default`), because the engine creates the `AVPlayer` on the main thread and AVFoundation
documents no thread safety for it. Drive the transport calls from the main thread as well. Position updates need a free main thread
(a running main run loop, so not a host that blocks main); `createAudioPlayer(coroutineContext =
Dispatchers.Default)` restores the 3.0 behavior. The
end-of-item notification is bound to the session of the item that posted it, so one already in flight when the source is
unloaded or replaced is dropped instead of marking the new source `Completed`.

**Loading progress** is detected by polling `AVPlayerItem.status` every 20 ms until it is
`ReadyToPlay` or `Failed`. Polling rather than KVO: key-value observing has no Kotlin/Native binding
that is safe against observing a deallocated object, and the loop runs only during loading — which
also makes `prepare()`'s cancellation contract hold on iOS.

**A failure after load** is reported: the engine observes `AVPlayerItemFailedToPlayToEndTime` and a late
`AVPlayerItem.status == Failed` and turns each into `Error(IllegalStateException)` at most once per loaded source.
Before 7.0.0 only the end-of-item notification was observed, so a stream that died mid-track left the state at
`Playing`.

**Seeks are exact.** `seekTo` asks AVFoundation for the requested playhead with zero tolerance, not the nearest sync
point. An end-of-item notification that was already queued on the main thread when another thread called `seekTo` away
from the end is dropped, and the player is set playing again if it was: an accepted seek supersedes an end that has not
been reported yet (the `PlaybackEngine` rule), so the player never ends `Completed` after a `seekTo` the user made
last. A `seekTo` made on another thread while the engine is already reporting an end on the main thread does not
supersede that end (the `PlaybackEngine` rule). A seek to or past the end does not supersede it, and its end is
reported (a looping source: see **Repeat**).

**Buffering** is reported through `isBufferingFlow` from `AVPlayer.timeControlStatus`: waiting to play at the
specified rate for a reason other than "evaluating buffering rate" counts as a stall.

**Repeat** (`RepeatMode.One`) seeks to `0`, plays and re-applies the rate when the end-of-item notification arrives,
so a short gap is possible; a source that was paused stays paused at its end. When such an end meets a `seekTo` to or
past the end that is not applied yet, the seek comes first: a playing source then goes round, a paused one stays at the
seek target. `AVPlayer` can post the end of such a seek after the seek, or even a later one away from the end, has
completed: a paused source stays where the latest seek put it then too, and a `play()` at the end goes round (the engine
seeks to `0` itself, because `AVPlayer` does not post that end again). A `release()` or `unload()` during a load ends it
at once and frees the `AVPlayer`; the player reports `Idle`.

**Errors** are `IllegalStateException` carrying the `AVPlayerItem`'s `localizedDescription` together with the underlying
`NSError`'s domain and code (and the underlying error's, when there is one), or
`IllegalArgumentException` for an asset that is not in the bundle or a URL `NSURL` refuses.
A load that fails or is cancelled releases its `AVPlayer`, item and end-of-item observer at once, as the
Android engine does with its `MediaPlayer`, rather than holding them until the next load.
This also holds when the caller is cancelled after the load's main-thread work finished but before its own dispatcher resumed it:
the `CancellationException` that `load` throws then takes the just-installed session with it, so a cancelled `load` never leaves
the engine loaded.
Every teardown (`release()`, a failed or a cancelled load) also detaches the item from its `AVPlayer`, so a stream the item was
buffering stops at once rather than when the garbage collector frees it, and the asset's own loading is cancelled, so an
abandoned load of a stalled stream does not keep its `AVPlayer` and item alive until the connection attempt ends.
A `release()` that lands while a load is in flight ends that `load` at once with an `IllegalStateException`, also while the
main thread is busy and also after the load's main-thread work finished but before its caller resumed: `load` never returns
normally for a source `release()` already freed (a `release()` after that check is ordered after the load, like any later call).
A `load` never switches or activates the audio session.
A cancelled `load` returns to its caller at once, even while the main thread is busy: the main-thread work runs as its own
coroutine and its cleanup happens when the main queue next turns (a load cancelled before that never creates a session).
Notifications are attributed to the load they belong to: no completion and no failure is reported for a source until `load` has
returned it (an end-of-item notification of a still-loading item is ignored; a stall is reported, and the player holds it
until the load settles, as `PlaybackEngineListener.onBufferingChanged` says), and a failure that arrives after the load's main-thread work
finished but before `load` returned to its caller is thrown by that `load` (the session is torn down), never delivered through
`onFailed`.

**Headless simulators.** In a headless or standalone iOS simulator (for example Gradle's `iosSimulatorArm64Test`), items
with an audio track fail with `-11800` (underlying `-12746`), so a consumer's tests should not rely on real audio playback
there; use `FakePlaybackEngine` (see [`06-testing.md`](06-testing.md)).

## Desktop

Two engine artifacts, both thin adapters over the matching desktop video engine of this suite (so the audio player
inherits engines that are already hardened). Pick one; see [`02-getting-started.md`](02-getting-started.md#desktop).

| Aspect | JavaFX (`kmptoolkit-audio-player-javafx`) | vlcj (`kmptoolkit-audio-player-vlcj`) |
|---|---|---|
| Licence | OpenJFX: GPL-2 + Classpath Exception | vlcj: GPL-3 or commercial; VLC: LGPL-2.1+/GPL-2.0+ |
| JDK / native | JDK 25; OpenJFX jars per OS and CPU; Linux needs the system `libavcodec` | JDK 21; an installed VLC 3.x of the **JVM's CPU architecture**; not Snap or Flatpak |
| Display needed | yes (headless gives `RuntimeUnavailable`) | no |
| Formats | MP3, AAC/M4A, WAV, AIFF, HLS (not Ogg, Opus, FLAC or raw ADTS `.aac`) | everything VLC plays |
| Volume | `MediaPlayer.volume` `0..1` | VLC volume `0..100`; never amplifies |
| `RepeatMode.One` | JavaFX `cycleCount = INDEFINITE` | VLC repeat; a short gap is possible |
| Buffering source | `STALLED` | VLC buffering events |
| Failure after load | `MediaException` from the engine | `VlcAudioPlayerException.Playback` |
| Speed range (`supportedSpeedRange`) | `0f..8f` | `0.03125f..32f` (libVLC 3 rate limits) |
| Pitch at speed other than 1 | not documented by OpenJFX and not measured by this library | kept (scaletempo) |
| `AudioSource.Asset` | classpath, then `assetDirectories`; a jar entry plays through a `jar:` URL | classpath, then `assetDirectories`; a jar entry is copied to a temporary file |
| Cleartext `http://` | allowed | allowed |
| Callback thread | JavaFX application thread | VLC event thread |
| JVM exit | `JavaFX-KeepAlive` keeps the JVM alive | daemon threads |
| Output device | the default device when playback starts; no API | the default device; selection is out of scope |
| Device change or loss | engine behaviour, not observed by this library; known OpenJFX history: JDK-8264737 (Windows default-device change) | engine behaviour |
| Interruptions, media keys, now playing | none | none |
| Load deadline | the common 30 s; the engine's own ready timer is disabled | the common 30 s; the engine's parse has no timer |

What differs from the phones and is worth knowing before you ship:

- **Seeking** on JavaFX snaps to the nearest key frame it chooses, and on macOS playback starts up to about a second
  after `play()`. A speed change made at the wrap of a loop is applied late.
- **A JavaFX `Media` keeps its file open until it is garbage collected**, so a played file stays open
  for a while after `release()`.
- **vlcj copies a jar asset to a temporary file** before it plays.
- **macOS asks the user for access** to protected folders (Desktop, Documents, removable volumes) the first time a
  file there is opened. The prompt comes from the OS, not from this library.
- **Cleartext `http://` is allowed**; desktop has no such policy.
- **Device change or loss** while playing is engine behaviour that this library does not observe; the player's state
  does not change because of it.

### JavaFX

**Packaging.** Ship the OpenJFX `javafx-base`, `javafx-graphics` and `javafx-media` jars built for the target OS and
CPU (a `jpackage` or Compose installer is built on its target OS anyway, so that host's classifier is the right one).
The `jlink` and ProGuard details, and `--enable-native-access=ALL-UNNAMED` on JDK 24 and newer, are the same as for the
video engine; see the [JavaFX video engine's notes](../kmptoolkit-video-player-javafx/05-platform-notes.md) and the
packaging section of this artifact's own docs.

**Threading.** Every `MediaPlayer` call runs on the JavaFX application thread, in call order. For remote sources
`Media(uri)` runs `Locator.init()` on its own daemon thread; after a remote load that timed out or was cancelled,
OpenJFX may keep that daemon thread and its HTTP connection for up to 5 minutes per attempt (its own `Locator`
timeouts, up to 5 attempts). This does not keep the JVM alive or block the player. Starting the toolkit takes up to
10 s the first time, which is why `prepare` does it off the calling thread and why `isJavaFxAudioPlayerAvailable()`
blocks its caller. The toolkit stays up after `release()`; the player is not the toolkit's owner. While it runs, the
non-daemon `JavaFX-KeepAlive` thread keeps the JVM alive, so end a program with `Platform.exit()` or
`exitProcess(...)`.

**`loadTimeout`.** The engine's own ready timer is disabled, and the common `loadTimeout` (30 s) is the only bound.
Two sources are silent on macOS, so only this deadline turns them into an error: a file JavaFX starts to parse but
cannot decode, and an `https` source whose TLS handshake fails. Both end as `Error(AudioPlayerLoadTimeoutException)`
after `loadTimeout`, and **never with `Duration.INFINITE`**. Do not pass `INFINITE` with this engine. A toolkit exit
during a load is different: the engine watches for it and reports `RuntimeUnavailable` at once.

**Errors.** `JavaFxAudioPlayerException.RuntimeUnavailable` (OpenJFX missing, the toolkit cannot start, or it has
exited); `FileNotFoundException` for an asset or file that is not there; JavaFX's `MediaException` for a source it
cannot open.

### vlcj

**Discovery.** The engine searches for a VLC whose architecture matches the JVM's. An Intel VLC does not load into
an arm64 JVM and the reverse, which is reported as `VlcAudioPlayerException.Unavailable`. `isVlcAudioPlayerAvailable()`
reports the same without playing anything and blocks its caller while it searches.

**Packaging.** To bundle VLC you distribute VLC and its licences apply to your distribution in addition to vlcj's
GPL-3; on macOS every bundled `.dylib`, plugins included, must be signed with your identity to pass notarization;
set `VLC_PLUGIN_PATH` if the plugins are not in VLC's default place relative to the library. On JDK 24 and newer add
`--enable-native-access=ALL-UNNAMED`. Under ProGuard keep `com.sun.jna.**` and `uk.co.caprica.vlcj.**`; the vlcj
video engine's [notes](../kmptoolkit-video-player-vlcj/05-platform-notes.md) have the rest.

**Errors.** `VlcAudioPlayerException.Unavailable` (libVLC not found or the wrong architecture) and `.Playback` (VLC
could not open or play the source, without detail; VLC's own log has it).

## Live playback

`createLiveAudioPlayer` needs no runtime permission and no engine artifact. What differs per platform:

**Android** (`AudioTrack`, float PCM). `start` requests audio focus and fails with `SessionRefused` when the system
does not grant it; `pause` gives the focus back, except during an interruption, so that its end is still heard. A loss
of focus pauses the player and is reported as an interruption; the end of a passing loss is only reported
(`InterruptionEnded`, `resumed = false`). With `VOICE_COMMUNICATION` the player holds `MODE_IN_COMMUNICATION` while it
is started (not while paused, interrupted or only open), through the owner the suite shares with the recorder; the app
has to declare `MODIFY_AUDIO_SETTINGS` for the mode to change. The audio focus is taken for good with `MEDIA` and for a
while (`AUDIOFOCUS_GAIN_TRANSIENT`) with `VOICE_COMMUNICATION`, so that music under a conversation comes back. When the
system asks the player to duck (below API 26, and for speech) it plays at a fifth of its volume until the focus is
back. A format the device cannot build a track for is `UnsupportedFormat`. `LivePlaybackConfig.otherApps` picks what
is asked for: `STOP`, `PAUSE` and `DUCK` the matching focus gain, `MIX` none.

While started, a `VOICE_COMMUNICATION` player also asks for `builtInOutput` (the call mode would otherwise play from the
earpiece): with a classic Bluetooth headset its call link is requested instead. A recording's wish wins over the
player's.

**iOS** (a player node on the suite's shared `AVAudioEngine`, which is what lets voice processing cancel its echo next
to a capture). With `managesAudioSession = true` (the default) the player holds the shared session for playback while
its output is open, so it does not take the input from a running recording; with `false` the app's own category has
to allow playback. A `VOICE_COMMUNICATION` player alone stays in `Playback` and never opens the microphone: voice
processing is switched on for it only while a recorder is attached to the engine. The system's end of an interruption
resumes nothing. The player keeps queued, beyond 60 ms, as much audio as the output takes to be heard (Bluetooth a few
hundred milliseconds, AirPlay seconds), measured at start and on a route change; `flush` drops it.
`LivePlaybackConfig.otherApps` becomes options of that hold: `DUCK` is `duckOthers`, `MIX` is `mixWithOthers`,
and `null`, `STOP` and `PAUSE` leave the session non-mixable, which stops the audio of other apps.
Other audio gets its turn back (the session is deactivated) with `null`, `DUCK` and `PAUSE`, never with `STOP`, only
when the player is released and no other holder of the suite is left, not on `pause`. The session is shared: a mix or duck asked by any holder applies to all of them. With an app-owned
session (`managesAudioSession = false`) only `null` is taken. A call interrupts a `MIX` player too.
`builtInOutput = EARPIECE` puts the session into `PlayAndRecord` (no microphone is opened) without the
loudspeaker default; this has not been observed on a device.

**Desktop** (`DesktopAudioBackend`). `AUTO` uses the native host where there is one (macOS, Windows, and Linux with
PulseAudio or PipeWire, all on JDK 22+) and Java Sound otherwise; `NATIVE` fails at `start` with `OutputUnavailable`
when there is none. Java Sound does not pair the output with an echo canceller, reports neither route changes nor
interruptions, and tells no latency of the system mixer and device, so there `drain` can end that much early. A device
that does not open in the requested rate and channel count is `UnsupportedFormat`.

None of the behaviour above has been observed on a device.

## The load deadline, everywhere

`AudioPlayerConfig.loadTimeout` (30 s by default) bounds `prepare` on **every platform**, Android and iOS included,
where it used to be unbounded. `Duration.INFINITE` disables it.

Two desktop steps are not cut short by it (or by cancellation): `prepare` returns only when they do. They are the first
toolkit start, the check of a file on a hung file system and the media probe of a load on
[JavaFX](../kmptoolkit-audio-player-javafx/05-platform-notes.md#known-issue-part-of-a-load-cannot-be-abandoned), and the
creation of the libvlc instance (the first `prepare` of an engine) on
[VLCJ](../kmptoolkit-audio-player-vlcj/05-platform-notes.md#known-limits).

## Behavior that is identical everywhere

- The state machine, every transition, and the clamping rules — they live in `commonMain`.
- The release contract, including double release and use-after-release.
- Position polling cadence and the fact that it stops outside `Playing`.
- Volume, mute and repeat as the player defines them, and the buffering flag's reset rules.
- Playback-speed clamping, and applying the rate on every `play()` and immediately while playing. On
  iOS the rate is assigned right after `AVPlayer.play()` too, because a player that has not reached
  its rate yet would otherwise drop it.
- `play()` from `Completed` rewinds and starts over. `MediaPlayer` does that on its own; `AVPlayer`
  would sit at the end, so the player seeks to `0` explicitly.
