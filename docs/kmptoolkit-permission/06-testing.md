# kmptoolkit-permission — Testing

Neither real controller can run in a unit test: one needs an activity with a system dialog on screen,
the other needs a device. Every interesting path through your own code — permanently denied, denied
once, limited, revoked while you were backgrounded — is therefore unreachable without a double. That
double is `FakePermissionController`, in `kmptoolkit-permission-testing`.

```kotlin
kotlin {
    sourceSets {
        commonTest.dependencies {
            implementation("io.github.jamal-wia:kmptoolkit-permission-testing")
        }
    }
}
```

It ships as a separate artifact so it never reaches your app's runtime classpath — see
[`../01-architecture.md`](../01-architecture.md#test-fixtures-ship-as-separate--testing-artifacts).

## `FakePermissionController`

```kotlin
public class FakePermissionController(
    defaultStatus: PermissionStatus = PermissionStatus.NotDetermined,
) : PermissionController
```

| Member | What it does |
|---|---|
| `defaultStatus` | what `check` answers for an unscripted permission — a fresh install by default |
| `setStatus(permission, status)` | pins the status for one permission — also how you model a change made in settings |
| `scriptRequest(permission, outcome)` | what a `request` resolves to, standing in for the user's answer; unscripted, a request that shows UI resolves to `Granted` |
| `checks` / `requests` | every permission passed to `check` / the single `request`, oldest first, as a snapshot |
| `batchRequests` | every collection passed to the batch `request`, as a list |
| `openedSettings` | every permission passed to `openSettings` |
| `settingsAvailable` | what `openSettings` reports; set `false` for the device that cannot open it |
| `holdRequests` | while `true`, requests suspend as if the system UI were on screen |
| `setAvailability(permission, availability)` / `defaultAvailability` | what `availability` answers: absent hardware, a service off |
| `availabilityChecks` | every permission passed to `availability` |
| `setRequestSurface(permission, surface)` | what a request shows: `SystemScreen` for a special access, `None` for nothing |
| `openedServiceSettings` | every service passed to `openServiceSettings` |
| `serviceSettingsAvailable` | what `openServiceSettings` reports, for every service (iOS answers `false` for Bluetooth) |
| `clearRecordings()` | drops the recordings, keeps what was scripted |

It works with every `Permission` — `CommonPermission` in shared tests, `AndroidPermission` and
`IosPermission` in platform tests — and models the OS in the ways that matter, each asserted by its
own tests. `IosPermission.Alarms` is scripted like any other entry: the fake needs no
`IosAlarmAuthorization`.

- **A request changes the status.** The `check` that follows a `request` agrees with what the request
  returned.
- **A request the OS would not show is not shown here either.** From `Granted`, `PermanentlyDenied`,
  `Restricted` or `Unavailable`, `request` returns that status and ignores the script. From `Limited`
  nothing is shown unless `setRequestSurface` says otherwise, because only some platforms and permissions
  can widen a limited grant: `scriptRequest` alone changes nothing there. To model a widening dialog,
  call `setRequestSurface(permission, RequestSurface.SystemDialog)` too.
- **"Ask every time" is opt-in.** After `setMayPromptWhenPermanentlyDenied(permission, true)` the fake
  answers `mayPromptWhenPermanentlyDenied` with `true`, and a `request` from `PermanentlyDenied` takes the
  `scriptRequest` answer (without one the status stays, as with a real permanent denial). Off by default.
- **`requestSurface` agrees with `request`.** A status that shows no UI reads `None`; otherwise it is what
  was scripted, or `SystemDialog` from `NotDetermined` and `Denied`.
- **The device is scripted apart from the grant.** `setAvailability` changes no status, and it is per
  permission although a real device shares one switch between several: a background-location test sets
  `Location` and `LocationBackground` both. iOS reports a location permission as refused while Location
  Services are off; to test that shape, set the status to `PermanentlyDenied` and the availability to
  `ServiceDisabled(Location, canOpenSettings = true, readsAsRefusal = true)`.
- **A channel value is its own entry.** The real controllers answer `NotificationChannel(id)` with the
  status of `Notifications`; the fake does not. Script the channel value itself (and `Notifications`
  too if your code reads both).
- **Requests are serialized**, as the real controllers' are. With `holdRequests`, a test can look at
  your code while the system UI is "up", cancel the request then, or check that a second request
  waits.
- **A cancelled request keeps the user's answer.** Cancel a request while `holdRequests` is `true` and
  its scripted outcome is stored when you clear the hold, before any held request resumes, so the next
  `check` sees it, as on both real controllers. A status changed meanwhile (for example by `setStatus`)
  to one that shows no UI is left alone. A request cancelled while only queued stores nothing. A
  cancelled batch stores only the permission whose dialog was up. On Android the runtime permissions
  that shared that dialog are answered too: use `setStatus` if your test needs that. Like the iOS
  controller, and unlike the Android one, the fake does not make the next request wait for a cancelled
  request's dialog.
- **`observe` follows every change**: `setStatus`, `request` and a changed `defaultStatus` re-emit,
  and only a *different* status is emitted. Collect with an `UnconfinedTestDispatcher` so each change
  is delivered before your next line runs.

**Not thread-safe**, deliberately. Drive it from one test dispatcher, as `runTest` does.

## The scenarios worth covering

### Granted — the happy path

```kotlin
@Test
fun `tapping record starts recording when the microphone is granted`() = runTest {
    val controller = FakePermissionController(defaultStatus = PermissionStatus.Granted)
    val presenter = RecorderPresenter(controller)

    presenter.onRecordTapped()

    assertTrue(presenter.isRecording)
}
```

### Denied once — your explanation must appear

```kotlin
@Test
fun `a first refusal asks the screen for an explanation`() = runTest {
    val controller = FakePermissionController()
    controller.setStatus(CommonPermission.Microphone, PermissionStatus.Denied(explainFirst = true))
    val presenter = RecorderPresenter(controller)

    presenter.onRecordTapped()

    assertEquals(
        PermissionFlowState.AwaitingExplanation(ExplanationMoment.AfterRefusal, ExplanationNext.SystemDialog),
        presenter.permissionState.value,
    )
    assertTrue(controller.requests.isEmpty(), "no dialog before the user has seen the explanation")
}
```

### Permanently denied — your settings prompt must appear, and the button must not be dead

```kotlin
@Test
fun `a permanently denied microphone offers system settings instead of another prompt`() = runTest {
    val controller = FakePermissionController()
    controller.setStatus(CommonPermission.Microphone, PermissionStatus.PermanentlyDenied)
    val presenter = RecorderPresenter(controller)

    presenter.onRecordTapped()
    presenter.onExplanationAccepted()

    assertEquals(listOf<Permission>(CommonPermission.Microphone), controller.openedSettings)
    assertTrue(controller.requests.isEmpty())
}
```

### Limited and unavailable — neither is a refusal

```kotlin
@Test
fun `approximate location still starts navigation`() = runTest {
    val controller = FakePermissionController()
    controller.setStatus(CommonPermission.Location, PermissionStatus.Limited)

    assertTrue(NavigationPresenter(controller).onStartTapped())
}

@Test
fun `an unavailable permission hides the feature instead of offering settings`() = runTest {
    val controller = FakePermissionController(defaultStatus = PermissionStatus.Unavailable)
    val presenter = RecorderPresenter(controller)

    presenter.onRecordTapped()

    assertFalse(presenter.isSettingsPromptVisible)
    assertTrue(controller.openedSettings.isEmpty())
}
```

### Revoked while backgrounded — the one everybody forgets

```kotlin
@Test
fun `a permission revoked while the app was away disables the feature`() = runTest(UnconfinedTestDispatcher()) {
    val controller = FakePermissionController(defaultStatus = PermissionStatus.Granted)
    val presenter = RecorderPresenter(controller)   // observes the microphone

    controller.setStatus(CommonPermission.Microphone, PermissionStatus.NotDetermined)

    assertFalse(presenter.isRecordButtonEnabled.value)
}
```

The same shape covers the settings trip: after accepting a settings explanation, set the status to
`Granted`, call your screen's resume, and assert it enables itself.

### Each explanation moment

Script the obstacle, pass the policy that stops for it, and assert the moment and `next`:

| Moment | Script | Policy |
|---|---|---|
| `BeforeFirstRequest` | nothing (`NotDetermined`) | `beforeFirstRequest = true` |
| `AfterRefusal` | `setStatus(p, Denied(explainFirst = true))` | default |
| `SettingsOnly` | `setStatus(p, PermanentlyDenied)` | default |
| `StillMissingAfterSettings` | accept the settings moment, leave the status, `refresh()` | `stillMissingAfterSettings = true` |
| `BeforeSettingsScreen` | `setRequestSurface(p, SystemScreen)` | default |
| `PartialGrant` | `setStatus(p, Limited)`, plus `setRequestSurface(p, SystemDialog)` for a dialog | `partialGrant = true` |
| `Restricted` | `setStatus(p, Restricted)` | `restricted = true` |
| `ServiceDisabled` | `setStatus(p, Granted)`, `setAvailability(p, ServiceDisabled(Location, true))` | `serviceDisabled = Explain` |
| `HardwareAbsent` | `setAvailability(p, HardwareAbsent)` | `hardwareAbsent = Explain` |
| `NotificationChannelDisabled` | `setStatus(channel, Granted)`, `setAvailability(channel, NotificationChannelDisabled(false))` | `notificationChannelDisabled = Explain` |

```kotlin
@Test
fun `a switched-off location service is explained and opens its settings`() = runTest {
    val controller = FakePermissionController(defaultStatus = PermissionStatus.Granted)
    controller.setAvailability(
        CommonPermission.Location,
        PermissionAvailability.ServiceDisabled(DeviceService.Location, canOpenSettings = true),
    )
    val flow = PermissionRequestFlow(
        CommonPermission.Location,
        controller,
        ExplanationPolicy(serviceDisabled = AvailabilityHandling.Explain),
    )

    flow.start()
    flow.explanationAccepted()

    assertEquals(listOf(DeviceService.Location), controller.openedServiceSettings)
}
```

### A batch

```kotlin
@Test
fun `the video call asks for camera and microphone together`() = runTest {
    val controller = FakePermissionController()
    controller.scriptRequest(CommonPermission.Camera, PermissionStatus.Granted)
    controller.scriptRequest(CommonPermission.Microphone, PermissionStatus.PermanentlyDenied)

    val started: Boolean = CallPresenter(controller).onCallTapped()

    assertFalse(started)
    assertEquals(listOf(listOf<Permission>(CommonPermission.Camera, CommonPermission.Microphone)), controller.batchRequests)
}
```

## Assert states, not strings

Assert on `PermissionFlowState`, `PermissionStatus` and what your presenter exposes, never on copy.
The module ships no text.

## Testing an Android controller directly

You almost never need to. The module's own `androidHostTest` suite shows the shape if you wrap one:
Robolectric, a `PermissionRequestHost` stub whose answer — and whose ability to answer at all — the
test dictates, and the internal factory seams for the API level and the manifest. The failure modes
worth copying are the ones a real device produces and a happy-path test never reaches: a host that
cannot launch, a host that throws, a dialog interrupted without an answer, and a dismissal (denied,
no rationale, no refusal remembered) — none of which may be recorded as a refusal.

The controller waits up to a second for a resumed activity before it launches any system UI (see
[platform notes](05-platform-notes.md#answers-arrive-before-the-resume)): a test that builds the real
controller over an `ActivityAccess` that never resumes pays that second, in virtual time under `runTest`,
once per request call.

Do not `release()` the `ActivityAccess` while a request is pending or before the controller is done
with: a special-access request over a released access waits until its caller is cancelled and holds the
request queue meanwhile. Cancel pending requests (or the scope that runs them) before releasing.

## What the module tests itself

- **`commonTest`**, run on both Android and iOS: every row of the flow's transition table, the
  no-op behaviour of every method outside its state, the `Requesting` lock, the revoked-while-away
  paths, the status properties, and the stability and uniqueness of every common id.
- **`androidHostTest`** under Robolectric: the status logic against a real `PackageManager`, the
  stored flags' lifecycle and the 2.x keys, every common and Android-only entry on both sides of the
  API levels where it changes, the manifest filter and the policy restriction, a foreign type,
  serialization of concurrent requests, cancellation mid-request, the shared batch dialog, every
  special access on its API levels with the request that waits for the user to come back, roles
  (unavailable, held, refused once and twice, granted from settings), device admins, accessibility
  services, `Runtime(name)` by protection level, the settings intents, the default host against a
  real `ComponentActivity` (including an activity recreated while the dialog is up), and the
  assertion that the merged library manifest contributes no permission.
- **`iosTest`**: the mapping from every authorization status each entry reads to a
  `PermissionStatus`, the missing-purpose-string path for every entry, the notification options, and
  a foreign type. The controller's own logic runs against a scripted fake of an internal port that
  carries every platform call (the real adapter delegates to the platform one to one): the request
  mutex, the batch de-duplication, the shared Bluetooth and calendar authorizations, the upgrade from a
  limited grant, the two-step background location request, the missing-purpose-string rule and its
  single warning, a refused prompt reading permanently denied, the re-read after a request, `observe`
  (activation, repeats, unregistering) and a caller cancelled while a prompt is up. The decision of
  the location prompt wait (which event ends it, that it ends once, cancellation included) runs against
  a test of its own. To check on a device: the adapter's one-line
  delegations, the timer and app-state notifications that drive that wait, the location and Bluetooth
  delegates, the real `Info.plist` lookup, the `canOpenURL` check before opening settings and
  `openURL`, the choice between EventKit's split (iOS 17+) and legacy requests and the matching
  purpose-string keys (the iOS 15/16 branch needs an iOS 15 or 16 runtime), and the real prompt of every
  entry.
- **`kmptoolkit-permission-testing`**: the fixture's own contract, including each place it claims to
  model the OS.
