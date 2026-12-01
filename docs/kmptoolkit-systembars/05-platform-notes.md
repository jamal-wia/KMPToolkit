# kmptoolkit-systembars — Platform notes

The platforms disagree about almost everything here: how many bars exist, who is allowed to
change them, and whether the change is pushed or pulled. The common API hides that, but it cannot
make the differences go away, and a few of them are visible from your code.

## What each platform actually supports

| | Android | iOS | Desktop (`jvm`) |
|---|---|---|---|
| Status bar icon style | Yes | Yes | **No** — no such bar |
| Navigation bar icon style | Yes | **No** — there is no navigation bar | **No** — no such bar |
| Hide the status bar | Yes | Yes | **No** — no such bar |
| Hide the navigation bar | Yes | No such bar — the axis drives `prefersHomeIndicatorAutoHidden` instead | **No** — no such bar |
| `HiddenBarBehavior` | Yes | **No** — a hidden status bar simply stays hidden | **No** |
| How it is applied | Pushed onto the window's insets controller | Pulled by UIKit from a view controller | Nowhere — every platform call is a no-op |
| Screen wake lock (`ScreenWakeLockController`) | Yes — `FLAG_KEEP_SCREEN_ON` | Yes — `idleTimerDisabled` | **No** — `setKeepScreenOn` is a no-op |

Axes a platform cannot honour are still tracked, still visible on `config`, and simply have no
effect there. Nothing throws and nothing warns: an app sharing one configuration across platforms is
the normal case, and a navigation-bar style is meaningful on one of them.

Desktop is the limit case of that rule rather than an exception to it. The target exists so a UI
tree shared with desktop compiles at all — see [`docs/01-architecture.md`](../01-architecture.md) —
and everything above the final platform push behaves identically: overrides layer, release restores
what was underneath, and `config` always holds the configuration the tree asked for.

One thing desktop does need from the host: `DialogWindowSystemBarsEffect` collects the controller's
configuration through `collectAsStateWithLifecycle`, which needs a `Dispatchers.Main`. A Compose
Desktop app has one through `kotlinx-coroutines-swing`; a composition on a plain JVM without it
fails with `IllegalStateException`.

## Permissions

**None.** This module declares no permission in its `AndroidManifest.xml`, and there is nothing for
you to declare either. Everything goes through the window's own insets controller, which is
available to any app for its own window. A test asserts this against a real package manager
(`LibraryManifestTest`) — see [`docs/01-architecture.md`](../01-architecture.md) on why a
library never merges a permission into its consumers.

## Android

### Icon styles depend on the API level

The module's `minSdk` is 24, and the platform only learned to style the icons later than that:

| | Works from | Below that level |
|---|---|---|
| Status bar icons (`statusBarIcons`) | API 23, so on every level this module supports | not applicable |
| Navigation bar icons (`navigationBarIcons`) | **API 26** | the flag does not exist; `navigationBarIcons` is tracked on `config` and has no effect on API 24 and 25 |

Nothing throws or warns on API 24 and 25 when a navigation-bar style is set, for the same reason
an unsupported axis is silent on iOS and desktop: an app sharing one configuration across levels
is the normal case. The status-bar axis therefore needs no version check in your code, and the
navigation-bar axis is only worth a check if your design depends on the icon colour on API 24
and 25, where it stays the system's own.

### `AutoSystemBarsIconStyle` and status-bar insets on API 24 to 29 (unverified on a device)

`AutoSystemBarsIconStyle` only samples while `WindowInsets.statusBars` or `navigationBars` is
non-zero, and it reads them through Compose's public inset API. In this module's Robolectric tests
on API 28 (and 24), after the composable has left composition and come back several times, Compose's
inset listener sometimes holds no inset at all until the window dispatches one again, so the
composable claims nothing until then. Nothing in this module installs or feeds that listener, and on
API 30 and above the same sequences pass. No behaviour of this kind has been seen on a physical
device, and whether it can happen on one has not been checked: on API 24 to 29, if the icon colour
of a screen that toggles `AutoSystemBarsIconStyle` stays stale after the toggle, a second
`WindowInsets` reader (for example `Modifier.statusBarsPadding()` above it) keeps the listener
installed and is the first thing to try.

### A `WebView` under `AutoSystemBarsIconStyle` before 6.0.0

Versions up to 5.0.0 (the sampler is identical on 4.0.0 and 5.0.0) replay the wrapped content
offscreen on every sample, in a second hardware renderer, on every Android level. A `WebView` inside
that content was reported (issue 13, found on 4.0.0) to flash blank for a few frames in every sixty,
never to draw its CSS `backdrop-filter` layers, and to keep an idle screen rendering about 16 frames
in 5 s; with `enabled = false` all three stopped. That the replay is the cause follows from the
platform source; the WebView-internal effects are the reporter's measurements, not something this
project has observed on a device. 6.0.0 reads the window with `PixelCopy` on Android 8.0+ and skips
the sample while a `WebView` is attached on API 24-25.

On 4.x and 5.x the workaround is to pause the probe while such a screen is shown: set
`enabled = false` through a pause counter, as in the guide's
[WebView, video and other platform views](03-guide.md#webview-video-and-other-platform-views).
While it is paused the bars follow the base configuration.

### Edge-to-edge is your call, not this module's

This module sets icon appearance and bar visibility. It does **not** call `enableEdgeToEdge()`.

That is deliberate. Going edge-to-edge changes how your whole app is measured — content draws under
the bars, and every screen becomes responsible for consuming the right insets. Flipping that from
inside a "set the status bar icons" call would silently change the layout of screens that never
asked. It is one line in your activity, next to the rest of your window setup:

```kotlin
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            navigationBarStyle = SystemBarStyle.auto(
                lightScrim = Color.TRANSPARENT,
                darkScrim = Color.TRANSPARENT,
            ),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        super.onCreate(savedInstanceState)
        setContent { App(systemBars) }
    }
}
```

On Android 15 (API 35) and above edge-to-edge is enforced for apps targeting that level, so this is
increasingly not a choice anyway.

**Use exactly this, not the no-argument `enableEdgeToEdge()`.** The no-argument form installs a
translucent navigation-bar scrim — `0xE6FFFFFF` or `0x801B1B1B`, chosen by the *system* night mode
rather than your theme on API 26–28 — and on API 29+ its `SystemBarStyle.auto` turns navigation-bar
contrast enforcement back **on**, which the runtime setter wins over any `enforceNavigationBarContrast`
theme attribute. On a device with three-button navigation the result is a faint band behind the bar
for the life of the activity. The transparent scrims remove the first; the explicit
`isNavigationBarContrastEnforced = false` after the call removes the second.

Nothing in this module re-applies either, by design — so an app that previously relied on a
controller calling `enableEdgeToEdge` on every write (a common hand-rolled pattern) loses that
side effect when it moves here, and has to state it once in `onCreate` as above.

### Create the controller before the first activity resumes

Create it in `Application.onCreate`. Not lazily, and not from composition.

The controller reaches a window through the currently resumed activity, which it learns about from
`Application.ActivityLifecycleCallbacks.onActivityResumed`. Android has no public way to ask which
activity resumed *before* those callbacks were registered, so a controller created later cannot
reach the window already on screen until the next resume — the user sees the wrong icon style until
they leave and come back, or rotate.

This bites dependency injection in particular. A lazy singleton is first resolved by whatever needs
it first, which is usually your theme — during composition. On Android the first composition runs
*after* `onResume`: the decor view is attached to the window in `handleResumeActivity`, after the
resume callbacks have already fired. So resolve it eagerly, right after the container starts:

```kotlin
class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        startKoin { androidContext(this@MyApplication); modules(appModules) }
        // Registers the activity tracker now, before any activity can resume.
        get<SystemBarsController>()
    }
}
```

The same applies to `createScreenWakeLockController`, and to any `ActivityAccess` you create
yourself for either. `ControllerCreationOrderTest` pins this down, including the late-created case.

With several windows of the app resumed (split screen, freeform, activity embedding), the wake-lock
hold flags each of them, not only the newest one; the release takes the flag off each again. A window
that refuses the write (a decor that was just removed) does not stop the others and nothing is thrown;
if it refused a release, the release is repeated when that window resumes.

A window write calls `Activity.onWindowAttributesChanged` before it returns. `setKeepScreenOn` called
from there is applied right after the pass over the windows that is running, so it wins as the last
call; until that pass ends, the windows may still show the older value. A system-bars change made from
there (below API 30 the bar writes are window flags) wins in the same way.

Insets themselves are Compose's job, not this module's: `WindowInsets.statusBars`,
`WindowInsets.safeDrawing`, `Modifier.windowInsetsPadding`.

### Bar background colours are gone

`Window.statusBarColor` and `Window.navigationBarColor` are deprecated, and from API 35 they do
nothing at all. That is why `SystemBarsConfig` has no colour: the colour behind a bar is whatever
your own UI draws there, and drawing it is a layout concern.

### Activity recreation

A rotation, a theme change, a font-size change and a multi-window resize all destroy the activity
and build a new window at platform defaults. The controller subscribes to its activity tracker's
resume callback and re-applies its current configuration to every activity that resumes after the
tracker exists — so both the base and every live claim survive, because they live in the controller
and not in the window. An activity that had *already* resumed when the tracker was created is not
among them; that is the reason for creating the controller in `Application.onCreate`, above.

This is also why the factory takes a `Context` rather than an `Activity`: holding an activity
across a configuration change is a leak, and the controller solves the problem internally with a
weakly-held, lifecycle-driven tracker instead.

### Dialogs, popups and bottom sheets

A `Dialog` or `ModalBottomSheet` renders into a **separate window** with its own insets
controller. Whatever the controller set on the activity's window does not reach it, and the bars
over an open sheet fall back to the platform default — dark icons, which are invisible on a light
app bar and unreadable in dark mode. A `Popup` is a bare view added to the window manager rather
than a dialog window; `DialogWindowSystemBarsEffect` does not cover it.

`DialogWindowSystemBarsEffect(controller)` at the top of the dialog's content lambda fixes the icon
styles (it applies the two icon styles to the dialog window, not bar visibility or the hidden-bar
behaviour). It detects the dialog window through Compose's `DialogWindowProvider` and does nothing when there is
none (in a `Popup`, whose layout is not one, or in ordinary activity content), so it is harmless if you call it
somewhere that turns out not to be a dialog.

### Behaviour of a hidden bar

`HiddenBarBehavior.SwipeToReveal` maps to `BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`; `StayHidden`
maps to `BEHAVIOR_DEFAULT`. `StayHidden` really does mean the user has no gesture that brings the
bar back — only use it where your own UI offers a way out.

## iOS

### The status bar is pulled, not pushed

Nothing on iOS can set the status bar directly. A view controller *declares* what it wants through
`preferredStatusBarStyle`, `prefersStatusBarHidden` and `prefersHomeIndicatorAutoHidden`, and UIKit
re-reads those values when it is told they changed. So `IosSystemBarsController` supplies the three
answers and invalidates the host when the configuration changes; the host has to be the controller
UIKit actually asks.

With a plain `ComposeUIViewController` that is the host itself:

```kotlin
private val systemBars = createSystemBarsController()

fun MainViewController(): UIViewController {
    val host = ComposeUIViewController { App(systemBars) }
    systemBars.hostViewController = host
    return host
}
```

If your app wraps Compose in a Swift view controller of its own, that wrapper is the one UIKit asks
— point `hostViewController` at it and return the values from its overrides:

```swift
class ComposeHostingController: UIHostingController<ContentView> {
    override var preferredStatusBarStyle: UIStatusBarStyle { SystemBars.shared.preferredStatusBarStyle }
    override var prefersStatusBarHidden: Bool { SystemBars.shared.prefersStatusBarHidden }
    override var prefersHomeIndicatorAutoHidden: Bool { SystemBars.shared.prefersHomeIndicatorAutoHidden }
}
```

A parent view controller overrides its children, so if Compose is embedded inside another
controller, that parent is the one that has to answer — or it must return its child from
`childForStatusBarStyle` / `childForStatusBarHidden` / `childForHomeIndicatorAutoHidden`.

### SwiftUI apps: make your host the window's root, and keep the scene lifecycle

This is the setup that most often silently ignores everything above. Under a SwiftUI `App`, the
window's root is a `UIHostingController` the app does not own, and Compose embedded through a
`UIViewControllerRepresentable` is a child it never forwards the status-bar questions to. Your
overrides compile, your host is attached, and UIKit never asks it.

Make the host the root yourself, from a scene delegate:

```swift
final class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?

    func scene(_ scene: UIScene, willConnectTo session: UISceneSession,
               options connectionOptions: UIScene.ConnectionOptions) {
        guard let windowScene = scene as? UIWindowScene else { return }
        let window = UIWindow(windowScene: windowScene)
        window.rootViewController = ComposeHostingController()
        window.makeKeyAndVisible()
        self.window = window
    }
}
```

and name it from `application(_:configurationForConnecting:options:)` in your `@main` app delegate
(or in `Info.plist`, if you do not generate the scene manifest).

Do **not** reach for the older app-delegate-owned `window` instead. It works today, but it leaves the
UIScene lifecycle, which Apple is making mandatory for apps built with current SDKs; and it creates
the window — and so the whole Compose tree — on every launch, including background ones such as a
`BGTaskScheduler` wake or a silent push, where a scene would not have connected at all.

### `Info.plist`

`UIViewControllerBasedStatusBarAppearance` must stay at its default of `true`, which means **not
present in `Info.plist`**. Setting it to `false` tells UIKit to ignore view controllers entirely and
use a single app-wide appearance, and nothing this module does will have any effect.

### `hostViewController` is held strongly

It is a plain settable property with no weak reference behind it, because the host outlives the
controller in every normal setup and a weak reference would only hide a wiring mistake. If your host
is torn down while the controller lives on, clear it — `systemBars.hostViewController = null` — or
`release()` the controller, which clears it for you.

One shape needs that clearing on every teardown: a view controller that *owns* the controller and
also assigns itself to `hostViewController` forms a retain cycle that Kotlin/Native's garbage
collector cannot break across the Objective-C boundary. Clear the property in the host's teardown.
The usual shape, an app-wide controller whose host is the root view controller, has no cycle.

### No navigation bar, but there is a home indicator

`navigationBarIcons` is tracked and ignored — there is no bar to style.

`SystemBarsVisibility.isNavigationBarVisible` is *not* ignored: it drives
`prefersHomeIndicatorAutoHidden`. The home indicator is not a navigation bar, but it is the nearest
thing a cross-platform "hide the bottom bar" claim can mean here, and a screen that goes fullscreen
on Android expects the same on iOS rather than a stray indicator left glowing over its content. So
`SystemBarsVisibility.Immersive` hides both bars on Android and hides the status bar and the home
indicator on iOS.

Two things it is not. It cannot be styled — there is no iOS equivalent of an icon style for it. And
"hidden" means *auto-hidden*: iOS fades the indicator out after a moment of no interaction near the
bottom edge and brings it straight back on the next touch there. That is the whole of what the
platform offers; it is not a bar that stays gone.

### Threading

`setNeedsStatusBarAppearanceUpdate()` is UIKit and therefore main-thread only. The controller
dispatches to the main queue when it is called from anywhere else, and calls through inline when it
is already there, so you never have to think about it.

## `ScreenWakeLockController`

### Desktop (`jvm`)

A no-op. Keeping a desktop display awake means talking to the host OS power manager, a different API
per platform and none of them reachable from plain JVM Compose, so `createScreenWakeLockController()`
on this target returns a controller whose `setKeepScreenOn` does nothing, whatever it is given. The
display follows the user's own power settings.

### Android

Backed by `Window.FLAG_KEEP_SCREEN_ON`, applied through an activity tracker. Every `Context`-based factory of this module
(`createScreenWakeLockController(context)` and `createSystemBarsController(context)`) shares one
tracker per `Application`, so however many controllers you create, and however often you create and
release them, one `ActivityLifecycleCallbacks` stays registered. A tracker you build yourself and pass
to the `ActivityAccess` overloads is yours, as before: it must outlive the controllers built on it, so clear
the wake lock (`setKeepScreenOn(false)`) or release the system-bars controller before you `release()` the
access. A controller over a released access can no longer reach any window, so a flag it set stays on it.

The controller subscribes to resume events only while there is something to re-apply: while the flag
is wanted, and afterwards until a release that arrived with no activity resumed has reached the
window that carried the flag. A window that is finishing or destroyed will never resume, so a release
owed to it (an activity that finishes, pauses, and only then has its owner release the flag) is dropped at
once instead of waiting for a resume that cannot come. A controller that was cleared with `setKeepScreenOn(false)` therefore
holds no subscription and is ordinary garbage, so creating one per screen or per session is
supported. The one case that waits: the window that was owed a release is destroyed without finishing
(the system reclaiming a stopped activity) and no window resumes afterwards. The platform gives no destroy
signal to act on, so the subscription is released at the next resume of any window; until then the
controller is retained, with a weak reference to the dead window and no activity pinned. One dropped while still `true` stays registered and keeps the screen awake, which is why
callers must clear it.

Several controllers count as one owner of the flag per window. A controller's release clears
`FLAG_KEEP_SCREEN_ON` only when no other live controller still holds that window, so per-screen
controllers with overlapping lifetimes (the new screen holds before the old one is torn down, as during a
navigation transition) do not undo each other, in either release order. The registry behind this is
weak and main-thread only, and keeps no controller alive.

The controller remembers whether it last set the flag on the *specific* activity it wrote to
(a weak reference), which is what makes rotation safe in both directions: a `true` held by the
controller is re-applied to the freshly recreated activity's window (which otherwise starts with the
flag unset), and a `false` that arrived while no activity was resumed is still delivered to that same
window the next time it resumes — it does not linger and keep the screen awake indefinitely. A
different activity — a different screen, not a recreation of the same one — never carried this
controller's flag and is left untouched either way.

No permission is required; `FLAG_KEEP_SCREEN_ON` needs none.

### iOS

Backed by `UIApplication.idleTimerDisabled`. No activity-tracker equivalent is needed: iOS hosts one
process-stable `UIWindow` for the app's whole lifetime, and the property is not reset by the OS on
its own. The write is dispatched to the main queue, the same way status-bar updates are. The value
it applies is the one from the most recent call, read when the write runs, so a call queued from a
background thread cannot overwrite a later call made on the main thread.

The flag is one switch for the whole process, and `kmptoolkit-video-player-compose` keeps it on
while a video plays. Both modules therefore go through one reference-counted holder in
`kmptoolkit-core`, which is why this module depends on `kmptoolkit-core` on iOS. The wake lock owns at most
one hold on it: `setKeepScreenOn(true)` takes it, `setKeepScreenOn(false)` gives it back, and the
timer stays disabled while either the wake lock or any playing surface still holds it. When the
last hold goes, the holder restores the value it found when the first one was taken, so an app
that disabled the timer itself keeps it disabled. Writing `idleTimerDisabled` directly from your
own code still conflicts with both, as the interface KDoc warns.

## `AutoSystemBarsIconStyle`

### Where the pixels come from, and what a sample costs

A sample never reads the whole frame: a full-screen `GraphicsLayer.toImageBitmap()` followed by
`toPixelMap()` copies the *entire* rendered frame back to the CPU, which on a 1080 × 2400 screen is
roughly 10 MB per copy, on the main thread. Every reader below reads a destination a few KB (or a
few rows) in size; do not "simplify" any of them into a full-screen readback. What differs is where
the pixels come from.

**Android 8.0 (API 26) and later: the window, through `PixelCopy`.**

- One `PixelCopy.request(window, decorRect, bitmap)` per sample copies the whole window into an
  `8 × R` bitmap. `R` is chosen so that at least two destination rows fall inside the thinnest bar
  (`R = ceil(2 × window height / thinnest bar)`, at most 256 rows), so the destination is at most
  `8 × 256 × 4 B` = 8 KB. The cap binds only for a bar thinner than `2H / 256` (18.75 px on a
  2400 px window); that bar then gets fewer than two rows, and a bar with no row centre inside it at
  all reads its nearest edge row. Each bar's rows are then handed to the same sparse grid as everywhere else: 8 columns, up to 2 rows spread over the bar.
- No content is drawn for a sample and no frame is scheduled by it: the probe's draw hook is a plain
  `drawContent()`, so on this path nothing is recorded into an offscreen layer. Both the request and
  the destination are fresh for every sample; a request still running when the sampler is cancelled
  (the host drops below `STARTED`, the composable leaves the composition) is ignored when it answers.
- According to the platform source this module was checked against, the copy runs synchronously on
  the main thread on API 26-33 and completes asynchronously on 34 and later, and the answer reaches
  the probe on the main looper either way. The cost on a real device has **not been measured**
  (RELEASING.md's device check records it). The worst case is a 500 ms fence wait inside the
  platform, which then answers with an error and is a skipped sample.
- It reads the last buffer this window queued, which can be a frame ahead of what the display shows.
  System bars, other windows and dim layers that the system composites above the window are not in
  it.
- A sample is skipped (nothing published, the previous claim kept) when there is no window (the view
  has neither a Compose dialog window nor an `Activity` behind it), when the probe's view is not the
  root of that window's decor (a `Popup`, an overlay), before the window has a size or a surface,
  when the request throws `IllegalArgumentException`, and on every `PixelCopy` result other than
  `SUCCESS`, an `ERROR_TIMEOUT` (the fence above) included. All of them are the same skip; see
  [When reads fail](#when-reads-fail).

**API 24 and 25: the probe's own content, behind a `WebView` guard.**

- No window copy exists. The probe records its content into a layer, replays the rows it wants
  into a scratch layer a few rows tall (two per bar) and reads that back, which is today's design
  and keeps the full-screen readback out. The replay is a second hardware renderer. A `WebView` is
  the one hosted view known to run foreign draw code (a draw functor) during that replay, so the
  probe skips the sample while one is attached anywhere in the same Compose view, also outside the wrapped content
  (the walk starts at the composition's own view: a deliberate over-approximation that never
  under-skips). Subclasses count; visibility does not, because the replay uses the display list
  recorded at the last frame, which still holds a `WebView` made invisible since.
- The walk and the offscreen draw run in the same main-thread turn. The skip is a failed attempt in
  the sense of [When reads fail](#when-reads-fail), and so is an empty layer (nothing recorded yet).

**iOS: the probe's own content.** The same scratch-layer replay, rasterised on the CPU; no native
view is touched. An empty layer (nothing recorded yet) is a skipped sample, not a successful one:
before 6.0.0 it was booked as a success.

**Desktop (`jvm`):** the probe never samples: a desktop window has no system bars, so the insets are
zero, and there is no reader at all.

The replay on API 24-25 does run foreign draw code (a `WebView`'s draw functor), and the cost of a
sample was never measured on a device on any platform, so this page makes no "imperceptible" claim
for any platform.

### What the probe cannot see

- **Android:** `SurfaceView` content (video, camera, some map SDKs), which is composited outside the
  window's own buffer, and other windows (dialogs, popups).
- **iOS:** non-overlay `UIKitView` content reads as a transparent hole, that is dark, so a white
  `WKWebView` under the bar gets light icons.
- **The side navigation bar** of a landscape phone with three-button navigation is not sampled: only
  the bottom inset is read.
- **Where Compose reports the bars.** The bars are read where Compose's `WindowInsets` reports them,
  and a View parent that consumes the insets makes Compose read zero, which turns the probe off.
- **API 24-25:** any screen while a `WebView` is attached anywhere in the same Compose view, even a
  hidden one or one outside the wrapped content (this includes most ad banners).

The workaround for each of them is the same: a screen-level `SystemBarsEffect` that claims the icon
axes, which wins over the probe (see the guide's
[WebView, video and other platform views](03-guide.md#webview-video-and-other-platform-views)).

### When reads fail

A sample that cannot read anything is skipped: nothing is published, nothing is booked, and the
previous claim stays in place. Three consecutive attempts that read nothing (a `null` read, a thrown
one, the API 24-25 `WebView` skip) make the probe publish an empty override once: the bars follow
the base configuration until a read succeeds again. The probe keeps attempting at the normal
cadence, any success resets the count and publishes normally, and the count also starts again at
every return to `STARTED`. A tick skipped as idle is not an attempt. `onSampled` fires for every
attempt, skipped ones included.

`FLAG_SECURE` is expected to work (the platform's readback rejects only protected buffers), but that
is unverified on a device: if it does not, every sample on such a window is a skip and the probe
withdraws its claim after the third.

### What has not been observed on a device

Everything above about a real `PixelCopy` or a real `WebView` is read from platform source and
from the reporter's measurements; this project has not run it on a device or an emulator. The
Robolectric tests prove the plumbing through a shadow `PixelCopy` and fakes, nothing about Chromium
or the platform's copy. RELEASING.md's "Systembars device check" is the row that closes these, and
until it is run each is **inferred**:

- that the offscreen replay is what makes a `WebView` flash blank and lose its `backdrop-filter`
  layers, and keeps an idle screen drawing, and that none of it happens with the window copy (0 idle
  frames after the change);
- the main-thread cost of the synchronous copy on API 26-33, and the cost on 34 and later;
- `FLAG_SECURE` behaviour;
- the latency of a triggered sample (the design aims at about two frames; when the renderer skips a
  frame itself the icons can lag the screen by up to two seconds, the idle re-sample bound);
- that the decisions agree with 5.0.0's on real content (rows are picked differently now, so thin
  mixed content can differ);
- whether the API 24-25 replay also harms a `TextureView` (only a `WebView` is guarded);
- whether three consecutive transient failures occur on healthy devices (the count of three was
  chosen without a device).

### Sampling only while visible (both platforms)

`repeatOnLifecycle(Lifecycle.State.STARTED)` means the sampling coroutines are cancelled the moment
the host drops below `STARTED` and restarted from scratch — first-tick rule included — on return to
the foreground. Without this, a `delay`-driven loop keeps ticking in a backgrounded app and rasterises
a scratch bitmap on every tick for no one to see; this is the actual origin of the module's
lifecycle-runtime-compose dependency, not a nice-to-have.

### Animation detection differs by platform

The periodic sample defers while `rememberIsAnimating()` reports `true`, up to a jittered cap so an
endless animation is still sampled occasionally. Android answers this from `Recomposer.hasPendingWork`
— true while anything awaits a frame, including a child animating only its own layer transform, which
never redraws the probe's root. iOS exposes no equivalent public signal, so `rememberIsAnimating()`
returns `null` there and the periodic gate falls back to its draw clock alone (`sinceLastDrawMs`,
written from the probe's root `drawWithContent`). In practice this means a
purely layer-driven animation (translation, alpha, scale with no recomposition) can defer a sample
longer on iOS than on Android before the jittered cap forces one anyway — bounded, never unbounded.

### Both bars are read from the same captured frame

On Android 8.0 and later both strips come from one `PixelCopy` of one buffer. Elsewhere both are
replayed from the same recorded frame in one `stripLayer.record` call. Either way the two bars'
decisions are always about a single consistent moment — never one bar's decision from one frame and
the other's from a frame recorded a tick later.
