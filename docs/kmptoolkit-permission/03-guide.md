# kmptoolkit-permission — Guide

From the simplest case to the ones that actually bite: the state machine, the lifecycle, batches,
the Android-only grants, and the mistakes.

## The state machine

`PermissionRequestFlow` has seven states. One is a question asked of *you*, one means the OS owns the
screen, one that the user was sent to a system screen, and the rest are resting points.

```
      start()                          explanationAccepted()
  Idle ──────► AwaitingExplanation ──────────────┬──────────► Requesting ──► Granted / Limited /
   │              │                              │               │           NotGranted
   │              │ explanationDeclined()        │               │
   │              ▼                              │               └──► AwaitingExplanation
   │          NotGranted (or Limited)            │                    (a service off, ...)
   │                                             └──► AwaitingReturnFromSettings
   └──► Requesting, Granted, Limited, NotGranted             │ refresh()
        (when the policy does not stop)                      ▼
                                              Granted / Limited / NotGranted / AwaitingExplanation
```

`start()` reads the status, the availability and what a request would show, and the
[`ExplanationPolicy`](#which-moments-stop-the-flow) turns that into a state. The complete transition
table is in [`04-api-reference.md`](04-api-reference.md#permissionrequestflow) and in the KDoc on
`PermissionRequestFlow`; every row of it is pinned by a test.

## The simplest useful screen

```kotlin
class CameraPresenter(controller: PermissionController) {

    private val flow = PermissionRequestFlow(CommonPermission.Camera, controller)

    val state: StateFlow<PermissionFlowState> = flow.state

    suspend fun onOpenCameraTapped() {
        if (flow.start() == PermissionFlowState.Granted) openCamera()
    }
}
```

Your UI observes `state`. When it becomes `AwaitingExplanation` you show your explanation and call
`explanationAccepted()` or `explanationDeclined()`. It is your component and your copy.

## Handling each state

| State | What your UI does | What it calls back |
|---|---|---|
| `Idle` | nothing — nothing is pending | `start()` on the user's action |
| `Requesting(surface)` | nothing; the OS owns the screen | — |
| `AwaitingExplanation(moment, next)` | your explanation, with a continue and a cancel | `explanationAccepted()` / `explanationDeclined()` |
| `AwaitingReturnFromSettings(trip)` | nothing | `refresh()` when the screen is back in the foreground |
| `Granted` | proceed | — |
| `Limited` | proceed with what was granted | see [Limited grants](#limited-grants) |
| `NotGranted(reason)` | degrade gracefully; leave a way to try again where it makes sense | `start()` again later |

Every method that does not apply to the current state is a no-op returning the state unchanged. A
double-tapped button therefore asks once, not twice, and nothing throws.

### The moments, and what accepting does

`next` says what `explanationAccepted()` will do:

| `next` | Accepting | Label the button like |
|---|---|---|
| `SystemDialog` | shows the system dialog | "Continue" |
| `SystemScreen` | opens the system screen that grants it; the request returns when the user is back | "Open settings" |
| `AppSettings` | opens the app's settings page | "Open settings" |
| `ServiceSettings` | opens the screen that turns the service on | "Turn on" |
| `None` | ends the flow | a single "OK": the explanation is informational |

`next` is a fact of the platform, not something you configure. To show only a message, render it for
any moment and call `explanationDeclined()` when the user closes it.

### The reasons a flow ends without a grant

| `NotGrantedReason` | Meaning | Worth offering |
|---|---|---|
| `RefusedInSystemUi` | the system dialog was refused, dismissed, or could not be shown | try again later, and a way to settings (`controller.openSettings(permission)`): see [the case no app can see](05-platform-notes.md#the-one-case-no-app-can-see) |
| `Declined(at)` | your explanation for `at` was declined | try again later |
| `PermanentlyDenied` | only Settings could help and the policy does not explain that | a settings button: `controller.openSettings(permission)`, then `flow.start()` on the next tap |
| `StillMissingAfterSettings(trip)` | the user came back without what was missing | try again later |
| `PartialOnly` | a `Limited` grant, and the flow requires full access | widening it |
| `Restricted` | parental controls or a device policy | nothing |
| `HardwareAbsent` | no such hardware | hide the feature |
| `ServiceDisabled(service)` | location, Bluetooth or NFC is off | turning it on |
| `NotificationChannelDisabled(groupBlocked)` | the notification channel, or its group, is off | turning it on |
| `Unavailable` | not on this OS, or not declared | hide the feature |
| `SettingsUnavailable` | the settings or service screen an explanation leads to could not be opened | a hint where to find it |

A request on a system screen (`SystemScreen`) cannot tell a screen that never opened (a device without it, a
`SystemScreenLauncher` of yours returning `false`) from a user who changed nothing: both end as still missing
after settings.

`ExplanationMoment`, `ExplanationNext`, `NotGrantedReason` and `DeviceService` can grow in a minor release: give
a `when` over them an `else` branch.

## Which moments stop the flow

`ExplanationPolicy` is the switch board. Its defaults stop after one refusal (when the platform advises
it), when only Settings can help, and before a request that leaves the app.

```kotlin
ExplanationPolicy(
    beforeFirstRequest = false,
    afterRefusal = AfterRefusalExplanation.WhenAdvised,   // Always, WhenAdvised, Never
    settingsOnly = true,
    stillMissingAfterSettings = false,
    beforeSettingsScreen = true,
    partialGrant = false,
    restricted = false,
    serviceDisabled = AvailabilityHandling.Ignore,         // Explain, End, Ignore
    hardwareAbsent = AvailabilityHandling.End,
    notificationChannelDisabled = AvailabilityHandling.Ignore,
)
```

`Explain` stops for your explanation, `End` goes straight to `NotGranted`, `Ignore` does not look.
A switch that is off does not mean the flow proceeds without the grant: it ends at the matching
`NotGranted`, or asks straight away where asking is what is left.

A policy is a plain value, so an app keeps one default and overrides it where a call site differs:

```kotlin
val appExplanations = ExplanationPolicy(beforeFirstRequest = true, stillMissingAfterSettings = true)

// The navigation screen needs location on and precise.
val navigation = PermissionRequestFlow(
    permission = CommonPermission.Location,
    controller = controller,
    policy = appExplanations.copy(serviceDisabled = AvailabilityHandling.Explain, partialGrant = true),
    requiresFullAccess = true,
)
```

**The purpose lives at the call site.** There is no purpose type to pass: the screen that builds the
flow already knows why it asks, so it words each moment for that purpose. Two screens asking for the
same permission for different reasons build two flows and write two sets of copy.

**A different policy per platform** is a value the platform code passes in: give the shared presenter an
`ExplanationPolicy` parameter, and build it in `androidMain` and `iosMain`, for example
`appExplanations.copy(beforeFirstRequest = true)` on iOS only.

**Per platform.** The moments are the same; which of them happen differs. iOS shows its dialog at most
once, so `AfterRefusal` happens only for the "always" location upgrade and `beforeFirstRequest` is the
place to explain there ([see below](#explain-before-asking-on-ios)). `Restricted` is a device policy on
Android and parental controls or MDM on iOS. `ServiceDisabled` and `HardwareAbsent` are read per
permission, see [platform notes](05-platform-notes.md#availability).

## Services switched off and missing hardware

`availability(permission)` answers a different question from the grant: can the capability be used at
all? By default the flow **ends** at `NotGranted(HardwareAbsent)` when the device lacks the hardware —
asking would be pointless — and **ignores** a switched-off service, so `Granted` is reported as before.
Set `serviceDisabled = AvailabilityHandling.Explain` to get the moment:

- The grant is asked first, the service checked after a usable answer, as Android apps usually do.
- The explanation has `next = ServiceSettings` where a screen can turn the service on. iOS has no
  screen for the Bluetooth switch, so there `next = None`.
- On return, `refresh()` reads the switch again.

**The iOS exception.** While Location Services are off, iOS cannot grant location: it reports the permission as
refused, or leaves it undetermined and shows no usable dialog. Asking, or sending the user to the app's settings
page for a refusal they never made, would be wrong, so with the grant missing the flow reports the switched-off
service even with `serviceDisabled = Ignore`, without asking first: it stops with
`AwaitingExplanation(ServiceDisabled(Location), ServiceSettings)` when `settingsOnly` is `true`, and ends at
`NotGranted(ServiceDisabled(Location))` when it is `false`. iOS offers no link to the system-wide switch, so the
screen opened is the app's page: tell the user where the switch is (Settings, Privacy & Security, Location
Services).

**iOS background location takes two steps.** From a permission never asked, the first request shows the "when in
use" dialog. Allowing it is not the background grant yet, so that flow rests at `NotGranted(RefusedInSystemUi)`
with "when in use" held. The next `start()` finds `AfterRefusal`, and accepting it offers "Always". Word the
first ending as "one more step", not as a refusal: `controller.check(CommonPermission.Location)` is usable then.
Asking for `CommonPermission.Location` in its own flow first avoids the ending altogether.

With `hardwareAbsent = Ignore` the flow goes on as if the hardware were there; on an iOS device without
motion hardware it then reaches the settings-only moment, because a request would show nothing.

## Notification channels and NFC

Two entries are about a switch more than about a grant. Like every switch they are **ignored by
default**: a flow reports `Granted` while the channel or NFC is off, until the policy asks it to look.

```kotlin
// The channel is the app's: create it first (yourself, or by posting with kmptoolkit-notification).
val orderUpdates = PermissionRequestFlow(
    permission = CommonPermission.NotificationChannel("orders"),
    controller = controller,
    policy = ExplanationPolicy(notificationChannelDisabled = AvailabilityHandling.Explain),
)

val tagReader = PermissionRequestFlow(
    permission = CommonPermission.Nfc,
    controller = controller,
    policy = ExplanationPolicy(serviceDisabled = AvailabilityHandling.Explain),
)
```

**A channel** is asked like `Notifications` (one grant, shared by every channel value), and looked at
only after a usable grant, since the app-wide switch overrides every channel. The moment is
`NotificationChannelDisabled(groupBlocked)` with `next = AppSettings`: accepting opens the channel's
page, or the app's notification page when the channel's group is what is off. A group switched back on
with the channel still off is a new moment. A channel that does not exist yet reads available. iOS has
no per-category switch, so the flow behaves exactly as a `Notifications` flow there.

**NFC** has no runtime grant: nothing is asked. With NFC off the moment is `ServiceDisabled(Nfc)` and
accepting shows the in-place NFC panel (Android 10+) or the NFC settings. A device without NFC (any
iPad, the Simulator, some phones) ends at `NotGranted(HardwareAbsent)`. iOS has no NFC switch.
Declarations are in [platform notes](05-platform-notes.md#common-permissions).

## Returning from settings

Accepting a moment whose `next` is `AppSettings` or `ServiceSettings` opens the screen and leaves the
flow at `AwaitingReturnFromSettings`. Call `refresh()` when your screen is back in the foreground:

- the obstacle is gone: `Granted` / `Limited`;
- it is still there: `AwaitingExplanation(StillMissingAfterSettings)` when
  `stillMissingAfterSettings`, otherwise `NotGranted(StillMissingAfterSettings)`;
- something else is now in the way (the service is on, but the permission is refused): the moment for
  that.

On Android a runtime permission that was set to "Ask every time" in settings still reads
`PermanentlyDenied`. So after a `SettingsOnly` trip, `refresh()` (and `start()`) makes one `request`
before it says "still missing": the dialog shows for "Ask every time" and a grant ends the flow as
granted; a permanent denial is answered at once with nothing on screen. This `refresh()` suspends
until the dialog is answered, so do not cancel it because the screen paused, since the dialog itself
pauses it. `rememberPermissionRequestFlow` takes care of that.

With `settingsOnly = false` the flow sends nobody to settings, so there is no trip to return from.
There `start()` makes that one request itself when such a permission is permanently denied: a user who
picked "Ask every time" gets the dialog on the next tap, and a permanent denial ends at
`NotGranted(PermanentlyDenied)` again.

A request that opens a system screen (`Requesting(SystemScreen)`, such as a special access) returns by
itself. If its coroutine is cancelled meanwhile, the flow waits at
`AwaitingReturnFromSettings(BeforeSettingsScreen)` for your `refresh()`. `reset()` forgets a pending
trip.

## The lifecycle: observe, or refresh on resume

A permission granted when your screen opened may be gone when it resumes. The user can revoke it in
settings, Android can auto-reset it for an app they have not opened in months, and an MDM profile
can withdraw it. None of that notifies you — but the controller re-reads every permission you
`observe` whenever the app comes back to the foreground:

```kotlin
controller.observe(CommonPermission.Location)
    .map { status -> status.isUsable }
    .collect { usable -> autoLocateEnabled = usable }
```

`observe` re-reads on every activity resume (Android) or every time the app becomes active (iOS), and
after every request through the same controller that covered the permission; it emits only on a
change. For long-lived UI state, `stateIn` it once per screen rather than collecting per composable.
`observe` follows the grant only, not `availability`.

A flow does not observe on its own. Call `refresh()` from your screen's resume:

```kotlin
suspend fun onScreenResumed() {
    when (flow.refresh()) {
        PermissionFlowState.Granted, PermissionFlowState.Limited -> enableTheFeature()
        else -> disableTheFeature()
    }
}
```

`refresh()` shows nothing except that one dialog after a settings trip, so it is safe on every resume, and it never discards a decision the
user made: a declined explanation or a refused dialog stays `NotGranted` until `start()` or `reset()`,
unless the permission was granted meanwhile. An ending that states a fact (`Restricted`,
`HardwareAbsent`, `ServiceDisabled`, `Unavailable`) returns to `Idle` once the fact is gone.

## Saving the state

A flow is memory only. To survive a recreation or a process death, save the state as a string and put it
back into a new flow:

```kotlin
class RecorderViewModel(controller: PermissionController, saved: SavedStateHandle) : ViewModel() {

    val microphone = PermissionRequestFlow(CommonPermission.Microphone, controller)

    init {
        saved.get<String>("microphone")?.let(PermissionFlowState::fromSavedString)?.let(microphone::restore)
        viewModelScope.launch { microphone.state.collect { saved["microphone"] = it.toSavedString() } }
    }

    fun onScreenResumed() {
        viewModelScope.launch { microphone.refresh() }
    }
}
```

`restore` is accepted only by an `Idle` flow; follow it with `refresh()` from the screen's resume, not
from `init`: before an activity is resumed Android cannot tell a permanent denial, and a restored
settings trip would be dropped without its request. `Requesting(SystemDialog)` is
saved as `Idle` and `Requesting(SystemScreen)` as
`AwaitingReturnFromSettings(BeforeSettingsScreen)`, because the system UI does not outlive the process
in a way a new flow could await. The format is stable across releases, and `fromSavedString` returns
`null` for anything it did not write. Keep one saved value per permission: the string does not name it.

With Compose, `rememberPermissionRequestFlow` does this for you; see the
[Compose guide](../kmptoolkit-permission-compose/03-guide.md).

## Two flows for one permission

Two screens can each hold a flow. The controller serializes system dialogs, so they never overlap, but
explanations are yours and both can be on screen. Accepting the second after the first obtained the
grant reads it again and reports `Granted` without asking.

## Denied once versus permanently denied

This is the distinction that makes the module worth having.

- **`AfterRefusal`** — the OS will still show its UI. Explain, then ask again. Android reaches this
  after the first refusal.
- **`SettingsOnly`** — asking may show nothing; settings can change it (on Android see ["Ask every time"](#returning-from-settings)). Android reaches this after the second refusal (on Android 11+ the second
  "Don't allow"; before it, "Don't ask again"), and a role after its second refusal; **iOS reaches it
  after the first**, because iOS shows its dialog at most once per install.

A dialog the user **dismissed** — back, or a tap outside it — is neither. On Android 11+ it changes
nothing, so the permission still reads `NotDetermined` and the next request shows the dialog again.
The flow ends that attempt at `NotGranted(RefusedInSystemUi)`, as it does when the host could not show
the dialog at all.

On Android the distinction rests on two flags this module persists, because Android's own API cannot
report it — see [`05-platform-notes.md`](05-platform-notes.md#the-stored-flags).

## Explain before asking, on iOS

Because iOS treats a refusal as final, explain *before* the first dialog for a permission users refuse
when surprised by it:

```kotlin
val microphone = PermissionRequestFlow(
    permission = CommonPermission.Microphone,
    controller = controller,
    policy = ExplanationPolicy(beforeFirstRequest = true),
)
```

`start()` then stops at `AwaitingExplanation(BeforeFirstRequest, SystemDialog)`. Whether that is worth a
screen is a product decision, which is why it is off by default. See the
[App Review note](05-platform-notes.md#app-review-and-screens-before-a-prompt) before you let the user
decline it.

## Limited grants

`PermissionStatus.Limited` — and the flow's `Limited` state — is a grant the app can use, narrower
than it asked for. Treat it as usable (`isUsable` is `true`). The flow offers two switches:

- `partialGrant = true` stops at `AwaitingExplanation(PartialGrant)`, whose `next` is `SystemDialog`
  where the system can widen the grant in a dialog and `AppSettings` where only Settings can. Declining
  ends at `Limited`.
- `requiresFullAccess = true` (a constructor parameter) ends at `NotGranted(PartialOnly)` instead of
  `Limited`, and declining the partial-grant explanation does too.

How a grant is widened depends on the entry:

| Entry | Limited means | To widen it |
|---|---|---|
| `Location`, `LocationBackground` | approximate location only (Android 12+, iOS 14+) | Android: `request` again — the dialog offers the upgrade to precise. iOS: set `IosPermissionOptions.temporaryFullAccuracyPurposeKey` and `request(CommonPermission.Location)` again (the full accuracy it grants lifts `LocationBackground` out of `Limited` too; `request(CommonPermission.LocationBackground)` itself still returns `Limited` at once), or call `requestTemporaryFullAccuracy(purposeKey)` — see [Temporary full accuracy (iOS)](#temporary-full-accuracy-ios); without either the user changes it in settings |
| `PhotoLibrary` | the user picked some photos (Android 14+ with `READ_MEDIA_VISUAL_USER_SELECTED` declared, iOS 14+) | Android: `request` again — the dialog lets the user change the selection. iOS: `presentLimitedPhotoLibraryPicker(viewController)`, or settings |
| `Contacts` | the user picked some contacts (iOS 18+) | the user changes it in settings, or your app uses the system contact picker |
| `Calendar` | write-only access granted instead of full (iOS 17+) | `request` again — iOS asks for the upgrade to full access |
| `Notifications` | provisional: delivered quietly to Notification Center (iOS) | `request` again — iOS shows the full prompt |

`canPrompt` is `false` for `Limited`, because whether a request shows anything depends on the
platform and the entry; `requestSurface` answers it.

### Temporary full accuracy (iOS)

When the user chose approximate location, iOS can lend the app full accuracy until the app's session
ends, after a prompt whose text is yours. Android offers the same upgrade through `request`, and so
can shared code on iOS, with one setting:

1. Add a purpose string to `Info.plist`, under a key of your choice in the
   `NSLocationTemporaryUsageDescriptionDictionary` dictionary (for example `NavigationKey`).
2. Give the key to the controller:

```kotlin
val controller: PermissionController = createPermissionController(
    options = IosPermissionOptions(temporaryFullAccuracyPurposeKey = "NavigationKey"),
)

// From Limited this now shows the iOS prompt, as it shows the precise-location dialog on Android.
val status: PermissionStatus = controller.request(CommonPermission.Location)
// Granted while full accuracy lasts, Limited when the user declined.
```

Or ask directly, without configuring the controller, from iOS-only code:

```kotlin
val status: PermissionStatus = requestTemporaryFullAccuracy("NavigationKey")
```

What to know:

- The grant is temporary. The next launch, and a long absence from the foreground, bring
  `Limited` back, so a status you observed as `Granted` can read `Limited` again;
  `controller.observe(CommonPermission.Location)` reports the change when the app is active again.
- Only from `Limited` does iOS show anything. In every other status `requestTemporaryFullAccuracy`
  returns the current status without a prompt, and `request(CommonPermission.Location)` behaves as
  before.
- Without `temporaryFullAccuracyPurposeKey`, `request(CommonPermission.Location)` from `Limited`
  returns `Limited` at once, as in 4.x.
- A batch can show the accuracy prompt right after the location prompt. With the key set, `request(listOf(CommonPermission.LocationBackground, CommonPermission.Location))`
  from `NotDetermined`, when the location prompt ends under an approximate grant, finds `Location` (listed second) already `Limited` and
  shows the temporary full-accuracy prompt next; a single `request(CommonPermission.Location)` from `NotDetermined` stops at `Limited`.
- `requestTemporaryFullAccuracy` is not serialized with a controller's requests, which never overlap
  each other. When the app has a controller, prefer `temporaryFullAccuracyPurposeKey` and `request`.
- A key that is not in `NSLocationTemporaryUsageDescriptionDictionary` is a programming error and is
  reported loudly: `createPermissionController` throws `IllegalStateException` naming the key when it
  is configured, and `requestTemporaryFullAccuracy` throws it in every status, before the status is
  read. iOS would terminate the app at the prompt otherwise, and `request` itself never throws.
- `kmptoolkit-location` has no dependency on this module and never asks for the upgrade itself; a
  reading of the location module flagged as approximate points here.

## Using the controller directly

Not every case needs the flow. A settings screen that only shows the current state wants `check()`:

```kotlin
val enabled: Boolean = controller.check(CommonPermission.Notifications).isUsable
```

The extension properties answer the questions a toggle actually asks:

| Property | `true` for |
|---|---|
| `isGranted` | `Granted` only — the full grant |
| `isUsable` | `Granted` and `Limited` — what a call site about to *use* the capability wants |
| `canPrompt` | `NotDetermined` and `Denied` — tapping would put the system UI on screen; otherwise the button should open settings, or not exist |

`check` never shows UI. It suspends — iOS answers some authorizations asynchronously and Android reads
and occasionally clears the stored flags — so call it from a coroutine, and `observe` instead of
polling it from a composition.

## Several permissions at once

```kotlin
val statuses: Map<Permission, PermissionStatus> = controller.request(
    listOf(CommonPermission.Camera, CommonPermission.Microphone),
)
```

The map has one entry per distinct permission, in your order. On Android every runtime permission in
the batch that can still show a dialog shares **one** system dialog — the user sees "Allow camera?"
and "Allow microphone?" back to back, without your app in between — and everything else (special
accesses, roles, background location, an entry already decided) is then requested one by one, in
order, and each step waits for the app to be back on screen before it asks. On iOS there is no shared dialog: each prompt follows the previous one.

Use a batch where the permissions belong to one feature and one explanation covers them all. Where
each needs its own explanation, drive a `PermissionRequestFlow` per permission instead — that is why
the flow takes exactly one.

Background location (and background body sensors) never joins the shared dialog: Android grants it
only on top of the foreground permission and silently ignores a request for both at once. Put
`Location` before `LocationBackground` in the batch, and the second is asked for once the first is
granted.

## Platform permissions from shared code

Shared code cannot name `AndroidPermission.ExactAlarm` or `IosPermission.Tracking`. When shared code
has to decide something about one, take the permission as a value:

```kotlin
// commonMain
class ExactReminders(private val controller: PermissionController, private val exactAlarm: Permission?) {
    suspend fun canBeExact(): Boolean = exactAlarm == null || controller.check(exactAlarm).isGranted
}

// androidMain
ExactReminders(controller, AndroidPermission.ExactAlarm)
// iosMain
ExactReminders(controller, exactAlarm = null)   // nothing to grant on iOS
```

A controller asked about a type it does not know — an `AndroidPermission` handed to the iOS
controller through such a parameter, say — answers `Unavailable` and shows nothing.

## Alarms (iOS 26+)

With [`kmptoolkit-scheduler-ringing`](../kmptoolkit-scheduler-ringing/03-guide.md#with-kmptoolkit-permission), use its
adapter instead: it is Kotlin only, and you write none of the Swift below.

`IosPermission.Alarms` is the AlarmKit authorization. AlarmKit has a Swift API only and Kotlin cannot call
it, so the app implements `IosAlarmAuthorization` in Swift, and this module stays free of Swift for everyone
who does not schedule alarms. In the app target, with `Shared` standing for your Kotlin framework (which
exports `kmptoolkit-permission`):

```swift
import AlarmKit
import Shared

final class AlarmKitAuthorization: NSObject, IosAlarmAuthorization {
    func status() async throws -> IosAlarmAuthorizationStatus {
        guard #available(iOS 26.0, *) else { return .notdetermined } // not called below iOS 26
        return map(AlarmManager.shared.authorizationState)
    }

    func request() async throws -> IosAlarmAuthorizationStatus {
        guard #available(iOS 26.0, *) else { return .notdetermined }
        return map(try await AlarmManager.shared.requestAuthorization())
    }

    @available(iOS 26.0, *)
    private func map(_ state: AlarmManager.AuthorizationState) -> IosAlarmAuthorizationStatus {
        switch state {
        case .notDetermined: return .notdetermined
        case .denied: return .denied
        case .authorized: return .authorized
        @unknown default: return .denied
        }
    }
}
```

An error thrown here needs no handling: the controller logs it and reads the status again. Hand the object to
your Kotlin code, which builds the controller with it:

```kotlin
// iosMain
fun permissionController(alarms: IosAlarmAuthorization): PermissionController =
    createPermissionController(options = IosPermissionOptions(alarmAuthorization = alarms))
```

Add a non-empty `NSAlarmKitUsageDescription` to `Info.plist`. `IosPermission.Alarms` then drives a
`PermissionRequestFlow` like any other entry. Ask before you schedule: AlarmKit shows the prompt by itself
when an alarm is scheduled while the authorization is undetermined, without your explanation in front of it.

On Android there is no such entry: what an alarm needs is `AndroidPermission.ExactAlarm` and, for a
full-screen alarm, `AndroidPermission.FullScreenNotifications`.

## Special access, roles and device admins

On Android three kinds of grant are not the permission dialog, and all three go through the same
`check` / `request` / `openSettings`:

- **A special access** (`AndroidPermission.SpecialAccess`: exact alarms, overlays, all-files access,
  usage stats, battery optimizations, notification-listener access, Do Not Disturb, media management,
  installing packages, full-screen notifications, keeping permissions when unused, and one of your
  accessibility services) is a toggle on a Settings screen. `request` opens that screen and suspends
  until an activity of your app is resumed again — the user coming back — then re-reads the status.
  Not granted reads `Denied(explainFirst = true)`: the screen can always be opened again, and sending
  a user out of the app unannounced is the worst way to ask. Nothing is stored.
- **A role** (`AndroidPermission.Role`, API 29+ — `Role.Home` for the default launcher, any other by
  its `RoleManager.ROLE_*` name) is a system dialog answering with a result. A first refusal reads
  `Denied(explainFirst = true)`; after the second, Android stops showing the dialog and the role reads
  `PermanentlyDenied` — `openSettings` then opens the default-apps screen.
- **A device admin** (`AndroidPermission.DeviceAdmin(component)`) is the "Activate device admin app"
  screen, which Android shows every time it is asked, so a refusal is never permanent.

```kotlin
// androidMain
suspend fun onBecomeLauncherTapped() {
    when (controller.request(AndroidPermission.Role.Home)) {
        PermissionStatus.Granted -> showHome()
        PermissionStatus.PermanentlyDenied -> controller.openSettings(AndroidPermission.Role.Home)
        else -> Unit
    }
}
```

`PermissionRequestFlow` works over all three. A special access and a device admin stop at
`AwaitingExplanation(BeforeSettingsScreen, SystemScreen)`, where you say "we are about to take you to
Settings"; so do Android 11+ background location and the other permissions Android grants on a system
screen. Battery-optimization exemption is reported the same way although Android shows it as an alert.

A special access request that is cancelled while the user is on the Settings screen leaves the screen
where it is; the next `check` or `observe` sees what the user did there.

Do not release an `ActivityAccess` while a permission controller built over it is still in use. Over a
released access no resume ever arrives. A special-access request, whether it starts after `release()` or
is already waiting in Settings when `release()` runs, therefore does not return until its caller is
cancelled, and later requests wait behind it. Cancelling it ends the wait at once and frees the queue. As
with any cancelled special-access request, the Settings screen stays where it is, nothing is recorded, and
the next `check` reads the real status. `observe` over a released access re-reads only after requests,
never on resume. In tests, cancel pending requests (or the scope that runs them) before releasing the
access.

A runtime request cancelled while its system dialog is up leaves that dialog on screen too. A request
queued behind it waits (up to 30 seconds) for the user to answer it, then shows its own dialog; if the
dialog is still up after that, the request returns the unchanged status without showing anything, as
for any launch the host refuses, and so do the requests after it until that dialog is answered (they do not
wait again). Cancelling the waiting request ends its wait at once.

## Any other Android permission: `Runtime(name)`

```kotlin
val phoneState = AndroidPermission.Runtime(Manifest.permission.READ_PHONE_STATE)
controller.request(phoneState)
```

The escape hatch for a permission this vocabulary does not model. It is handled by the permission's
protection level on the device: a **dangerous** permission gets its own dialog and the same refusal
bookkeeping as every typed entry, with its flags keyed by the name; **any other** level (install-time,
signature, privileged, development) cannot be prompted for, and reads `Granted` when the app holds it
and `Unavailable` otherwise; a name **unknown to the device** reads `Unavailable`. It knows nothing of
a permission's history across API levels — prefer a typed entry where one exists.

## Scanning for Bluetooth devices

A device picker that lists what is nearby and then connects needs `BluetoothScan` to list and
`BluetoothConnect` to connect — one batch:

```kotlin
suspend fun canOpenPicker(): Boolean =
    controller.request(listOf(CommonPermission.BluetoothScan, CommonPermission.BluetoothConnect))
        .values.all { it.isGranted }
```

- **Below Android 12 the scan permission is location.** `BluetoothScan` then reports and requests
  exactly what `Location` does, so the user sees the location dialog. Say in your own copy, before the
  request, that listing Bluetooth devices is why.
- **From Android 12 the manifest decides.** Declare `BLUETOOTH_SCAN` with
  `android:usesPermissionFlags="neverForLocation"`. Without it the entry reads `Unavailable`, a request
  shows nothing, and the controller logs a warning naming the attribute.

A granted scan still finds nothing with Bluetooth off, or — below Android 12 — with location services
off; neither is a permission, and `availability` reports both. To let the user pick one device to pair with, Android's
`CompanionDeviceManager` shows a system chooser that needs neither permission.

## How settings screens open (Android)

`openSettings()`, `openServiceSettings()` and every special-access request leave the app for a system screen, and which task
that screen lands in decides where Back goes, what Recents shows, and whether a kiosk app's lock-task
allowlist still applies. That decision is a `SystemScreenLauncher` from `kmptoolkit-activity`, the
factory's `systemScreenLauncher` parameter. The default is `SystemScreenLauncher.callerTask` on the
controller's `ActivityAccess`:

- Called on the main thread with an activity resumed, the screen is started from that activity with no
  task flags, so it lands on your task, Back returns to the screen that asked, and a two-pane Settings
  shows it in a single pane.
- Off the main thread, or with no activity resumed, it opens in a task of its own
  (`FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_NEW_DOCUMENT`).

The defaults of all the suite's factories side by side are in
[`kmptoolkit-activity`'s guide](../kmptoolkit-activity/03-guide.md#opening-system-screens).

### A kiosk (lock-task) app

A lock-task app keeps every screen out of its locked task with `SeparateTask` — `callerTask` would
put Settings inside it, where the allowlist no longer confines it. Settings in a separate task needs
its package on the allowlist, and that allows the **whole** Settings package while it is on the
list, not just the one screen. So open the allowlist only for the screens you expect, close it again
if the launch did not happen — it returned `false` or threw — and otherwise close it when your app
resumes:

```kotlin
val kiosk = SystemScreenLauncher { request ->
    when (request.kind) {
        PermissionScreen(AndroidPermission.ExactAlarm), PermissionScreen(CommonPermission.Notifications) -> {
            settingsWindow.open() // yours: adds the Settings package to the lock-task allowlist
            val launched: Boolean = try {
                SystemScreenLauncher.SeparateTask.launch(request)
            } catch (cause: Exception) {
                settingsWindow.close()
                throw cause
            }
            if (!launched) settingsWindow.close()
            launched
        }
        else -> SystemScreenLauncher.SeparateTask.launch(request)
    }
}
// …and settingsWindow.close() in your activity's onResume.

val controller = createPermissionController(context, storage, activityAccess, systemScreenLauncher = kiosk)
```

### Logging each launch without changing it

A launcher that only observes wraps the **same** default the factory would have used — otherwise
adding a log line silently moves the screens to another task:

```kotlin
val activityAccess: ActivityAccess = createActivityAccess(application)
val controller = createPermissionController(
    context = application,
    storage = storage,
    activityAccess = activityAccess,
    systemScreenLauncher = SystemScreenLauncher { request ->
        Log.i("Screens", "opening ${request.kind}")
        SystemScreenLauncher.callerTask(activityAccess).launch(request)
    },
)
```

### What the launcher receives

One call per `openSettings()`, special-access request or `openServiceSettings()`, with kind
`PermissionScreen(permission)` (or `ServiceSettingsScreen(service)` for a service) and every candidate
intent at once: one or more, most specific first — this app's own page, then the
generic list of the same access where the platform has one, and for `openSettings` of a runtime
permission the app's details page. `SeparateTask` and `callerTask` open the first one the device can
show. Returning `false`, or throwing, makes that call return `false` (or the request return the
status unchanged), and is logged. The candidates per screen are in
[`05-platform-notes.md`](05-platform-notes.md#special-accesses).

## Bringing your own host (Android)

The default `ActivityResultPermissionRequestHost` covers every `ComponentActivity`. If your app
already owns its `registerForActivityResult` plumbing — or shows dialogs from something that is not a
`ComponentActivity` — implement `PermissionRequestHost` and pass it as `host`. Its two members show the
permission dialog for a list of Android permission strings and start an intent for a result (roles,
device admins); each must call back exactly once when it returns `true`, and never when it returns
`false`. The controller always calls them on the main thread. See
[`04-api-reference.md`](04-api-reference.md#permissionrequesthost-android-only).

## Mistakes worth avoiding

- **Requesting without declaring.** A permission missing from your manifest or `Info.plist` reads
  `Unavailable` and logs a warning; a request shows nothing. Check
  [`05-platform-notes.md`](05-platform-notes.md) first.
- **Building the Android controller after the first activity resumed.** Its activity tracker is then
  not told about the activity already on screen, and the first request finds no activity to show its
  dialog from. Build it in `Application.onCreate`.
- **Sending an `Unavailable` user to settings.** There is nothing to switch on there.
- **Asking for background location first.** Without the foreground grant Android shows nothing, so the
  flow ends at the settings-only moment. Drive `Location` to a grant, then `LocationBackground`.
- **Treating `Limited` as refused.** An approximate location or a few photos is usually enough;
  `isUsable` is the check for "may I proceed".
- **Calling `request` or `flow.start()` from a resume.** Ask on a user's action. A request answered with nothing on screen
  may still pause and resume the activity, so a request made on every resume repeats without end. On
  resume use `check`, `observe` or `flow.refresh()`.
- **Forgetting `refresh()` on resume.** After a settings trip the flow stays at
  `AwaitingReturnFromSettings` until something reads the system again.
- **Treating `openSettings() == true` as consent.** It means a screen was handed to the system. Read
  the status when the user is back — `observe` does that for you.
- **Asking on app start.** Both platforms give you one good moment to ask. Spending it on a splash
  screen, before the user has seen why the permission matters, is how a permission becomes
  permanently denied on the first run. On iOS App Tracking Transparency is not even shown then: a
  request before the app is active returns `NotDetermined` at once.
- **Reading `state.value` while a `start()` is in flight** expecting the outcome — it will be
  `Requesting`. Use the return value.
- **Cancelling the coroutine that asked.** A cancelled `start()` abandons the answer: the flow returns to
  `Idle` (or waits at `AwaitingReturnFromSettings` after a system screen). Launch it in a scope that
  lives as long as the screen, such as `viewModelScope`.

## Read next

- [`04-api-reference.md`](04-api-reference.md) — every public symbol
- [`05-platform-notes.md`](05-platform-notes.md) — manifest, `Info.plist`, and what each entry maps to
- [`06-testing.md`](06-testing.md) — driving your own screen through every state
