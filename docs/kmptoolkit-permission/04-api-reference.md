# kmptoolkit-permission — API reference

Every public symbol, its contract, and its thread-safety. Package
`io.github.jamal_wia.kmptoolkit.permission` throughout.

## `Permission`

```kotlin
@SubclassOptInRequired(ToolkitInternalApi::class)
public interface Permission {
    public val id: String
}
```

Anything a `PermissionController` can check and request. The interface is open only because Kotlin
does not let a sealed hierarchy span the source sets of one multiplatform module; implementing it is
an opt-in to internal API (`ToolkitInternalApi`, from `kmptoolkit-core`), and a controller answers
`Unavailable` for any type it does not know. Exhaustive `when` is possible over each sealed
sub-hierarchy below, not over `Permission` itself.

`id` is stable across releases: the Android controller keys its stored flags by it, and every entry
that existed in 2.x keeps its 2.x enum name (`CAMERA`, `MEDIA_AUDIO`, `EXACT_ALARM`, …). It is also
yours to use for your own persisted data about a permission.

## `CommonPermission`

```kotlin
public sealed interface CommonPermission : Permission {
    data object Notifications        // id "NOTIFICATIONS"
    data object Microphone           // "MICROPHONE"
    data object Camera               // "CAMERA"
    data object Location             // "LOCATION"
    data object LocationBackground   // "LOCATION_BACKGROUND"
    data object AudioLibrary         // "MEDIA_AUDIO"
    data object BluetoothConnect     // "BLUETOOTH_CONNECT"
    data object BluetoothScan        // "BLUETOOTH_SCAN"
    data object BluetoothAdvertise   // "BLUETOOTH_ADVERTISE"
    data object PhotoLibrary         // "PHOTO_LIBRARY"
    data object PhotoLibraryAdd      // "PHOTO_LIBRARY_ADD"
    data object Contacts             // "CONTACTS"
    data object Calendar             // "CALENDAR"
    data object CalendarWriteOnly    // "CALENDAR_WRITE_ONLY"
    data object MotionActivity       // "MOTION_ACTIVITY"
    data object Nfc                  // "NFC"

    data class NotificationChannel(val channelId: String)   // id: NOTIFICATIONS:<channelId>

    public companion object {
        public val entries: List<CommonPermission>
    }
}
```

The permissions both platforms have. Each entry's KDoc states what it maps to on each platform and how
the platform's states fold into `PermissionStatus`; the tables are in
[`05-platform-notes.md`](05-platform-notes.md). The set can grow in a minor release.

`NotificationChannel(channelId)` is notifications on one of the app's channels: its status, request,
stored flags, `observe` and request surface are those of `Notifications`, and `availability` adds the
channel's own switch. A blank `channelId` throws `IllegalArgumentException`. It takes a parameter, so
it is not in `entries`.

`Nfc` has no runtime grant: its status says whether the app may use NFC at all, `availability` whether
it works now, and `requestSurface` is always `None`.

## `AndroidPermission` (Android only)

```kotlin
public sealed interface AndroidPermission : Permission {
    public sealed interface SpecialAccess : AndroidPermission

    // Special accesses — a toggle on a Settings screen
    data object ExactAlarm                 // "EXACT_ALARM"
    data object Overlay                    // "OVERLAY"
    data object WriteSettings              // "WRITE_SETTINGS"
    data object AllFilesAccess             // "ALL_FILES_ACCESS"
    data object UsageStatsAccess           // "USAGE_STATS_ACCESS"
    data object IgnoreBatteryOptimizations // "IGNORE_BATTERY_OPTIMIZATIONS"
    data object NotificationListenerAccess // "NOTIFICATION_LISTENER_ACCESS"
    data object DoNotDisturbAccess         // "DO_NOT_DISTURB_ACCESS"
    data object MediaManagement            // "MEDIA_MANAGEMENT"
    data object InstallPackages            // "INSTALL_UNKNOWN_APPS"
    data object FullScreenNotifications    // "FULL_SCREEN_INTENT"
    data object KeepPermissionsWhenUnused  // "KEEP_PERMISSIONS_WHEN_UNUSED"
    data class AccessibilityService(val component: ComponentName) // "ACCESSIBILITY_SERVICE:<component>"

    // A system screen answering with a result
    data class DeviceAdmin(val component: ComponentName)          // "DEVICE_ADMIN:<component>"
    data class Role(val name: String) {                           // id = name
        companion object { val Home: Role }                       // RoleManager.ROLE_HOME
    }

    // Android-only runtime permissions
    data object NearbyWifiDevices          // "NEARBY_WIFI_DEVICES"
    data object LocalNetwork               // "LOCAL_NETWORK"
    data object BodySensors                // "BODY_SENSORS"
    data object BodySensorsBackground      // "BODY_SENSORS_BACKGROUND"
    data class Runtime(val name: String)   // id = name

    public companion object {
        /** Every SpecialAccess that takes no parameter. */
        public val specialAccesses: List<SpecialAccess>
    }
}
```

- **`SpecialAccess`** — `request` opens its Settings screen through the `SystemScreenLauncher` and
  suspends until an activity of the app is resumed again, then re-reads the status. Over a released
  `ActivityAccess` no resume arrives and it waits until cancelled (see the special-access section of
  [the guide](03-guide.md)). Not granted is
  `Denied(explainFirst = true)`. Below the API level that introduced it, an access the OS used to give
  every app is `Granted`; one that did not exist is `Unavailable`. Nothing is stored.
- **`AccessibilityService(component)`** — enabled when `component` is in
  `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`; a component the package manager does not know as a
  service is `Unavailable`. Opens the accessibility settings list.
- **`DeviceAdmin(component)`** — `DevicePolicyManager.isAdminActive`; a receiver the package manager
  does not know is `Unavailable`. `request` starts `ACTION_ADD_DEVICE_ADMIN` through the host's
  `launchForResult` and re-reads; a refusal is `Denied(explainFirst = true)`, never permanent.
  `openSettings` opens the security settings.
- **`Role(name)`** — `Unavailable` below API 29 or when `RoleManager.isRoleAvailable` is `false`;
  `Granted` while held. `request` starts `RoleManager.createRequestRoleIntent` through the host's
  `launchForResult`; a first refusal is `Denied(explainFirst = true)`, a second `PermanentlyDenied`.
  A blank `name` throws `IllegalArgumentException`. `openSettings` opens the default-apps screen.
- **`NearbyWifiDevices`** — `NEARBY_WIFI_DEVICES` from API 33; below it, `Location` in every respect.
- **`LocalNetwork`** — `ACCESS_LOCAL_NETWORK` on API 37+ for an app targeting 37+; `Granted` otherwise.
- **`BodySensors`** / **`BodySensorsBackground`** — `BODY_SENSORS` / `BODY_SENSORS_BACKGROUND` up to
  API 35, the Health Connect `READ_HEART_RATE` / `READ_HEALTH_DATA_IN_BACKGROUND` from API 36. The
  background entry is `BodySensors` below API 33 and is requested only once `BodySensors` is granted.
- **`Runtime(name)`** — by protection level on the device: dangerous gets a dialog and the full
  bookkeeping keyed by `name`; any other level is `Granted` when held and `Unavailable` otherwise,
  never prompting; unknown to the device is `Unavailable`. A blank `name` throws
  `IllegalArgumentException`.

## `IosPermission` (iOS only)

```kotlin
public sealed interface IosPermission : Permission {
    data object Tracking            // "TRACKING"
    data object SpeechRecognition   // "SPEECH_RECOGNITION"
    data object Reminders           // "REMINDERS"
    data object FocusStatus         // "FOCUS_STATUS"
    data object Alarms              // "ALARMS"

    public companion object {
        public val entries: List<IosPermission>
    }
}
```

`ATTrackingManager`, `SFSpeechRecognizer`, EventKit reminders (full access from iOS 17) and
`INFocusStatusCenter`, and AlarmKit (iOS 26+) through the app's own
[`IosAlarmAuthorization`](#iosalarmauthorization-ios-only). Each needs its purpose string — see
[`05-platform-notes.md`](05-platform-notes.md#ios).

## `PermissionStatus`

```kotlin
public sealed interface PermissionStatus {
    public data object Granted : PermissionStatus
    public data object Limited : PermissionStatus
    public data class Denied(public val explainFirst: Boolean = false) : PermissionStatus
    public data object PermanentlyDenied : PermissionStatus
    public data object NotDetermined : PermissionStatus
    public data object Restricted : PermissionStatus
    public data object Unavailable : PermissionStatus
}

public val PermissionStatus.isGranted: Boolean
public val PermissionStatus.isUsable: Boolean
public val PermissionStatus.canPrompt: Boolean
```

| Case | Meaning | Reached on Android | Reached on iOS |
|---|---|---|---|
| `Granted` | usable now, in full | permission granted; an entry with no runtime grant on this API level; a special access, role or admin held | authorized; ephemeral notifications |
| `Limited` | usable, narrower than asked | approximate-only location; photos the user picked (API 34+) | reduced-accuracy location; limited photo library; limited contacts (iOS 18+); write-only calendar for `Calendar`; provisional notifications |
| `Denied(explainFirst = true)` | refused, the system UI can be shown again, explain first | after the first refusal through the dialog; a special access, role (refused once) or device admin not granted | "when in use" for `LocationBackground`, before the upgrade was asked |
| `Denied(explainFirst = false)` | refused, no explanation advised | asked before, but no activity to read the rationale from | never |
| `PermanentlyDenied` | asking may show nothing; settings can change it. Android: also "Ask every time" picked after a refusal, where `request` shows the dialog | the second refusal; a role refused twice; notifications switched off below API 33 | any refusal |
| `NotDetermined` | the next request shows the system UI, as far as the app can tell | never asked; a dismissed dialog; a permission refused in settings before the app ever asked | never asked |
| `Restricted` | withheld by something other than the user | revoked by a device policy | parental controls or an MDM profile |
| `Unavailable` | nothing to grant here | not on this API level or device; not declared in the manifest; `BluetoothScan` without `neverForLocation`; a type the controller does not know | no purpose string in `Info.plist`; a type the controller does not know |

`isGranted` is `true` only for `Granted`; `isUsable` for `Granted` and `Limited`; `canPrompt` for
`NotDetermined` and `Denied`. The set can grow in a minor release.

## `PermissionController`

```kotlin
public interface PermissionController {
    public suspend fun check(permission: Permission): PermissionStatus
    public suspend fun request(permission: Permission): PermissionStatus
    public suspend fun request(permissions: Collection<Permission>): Map<Permission, PermissionStatus>
    public fun observe(permission: Permission): Flow<PermissionStatus>
    public fun openSettings(permission: Permission): Boolean

    public suspend fun availability(permission: Permission): PermissionAvailability = PermissionAvailability.Available
    public fun requestSurface(permission: Permission, status: PermissionStatus): RequestSurface =
        if (status.canPrompt) RequestSurface.SystemDialog else RequestSurface.None
    public fun mayPromptWhenPermanentlyDenied(permission: Permission): Boolean = false
    public fun openServiceSettings(service: DeviceService): Boolean = false
}
```

The last four have default bodies, which are what a controller that knows nothing more should answer;
both platform controllers override all of them.

- **`check`** shows no UI. It suspends on both platforms — iOS answers some authorizations
  asynchronously, and Android reads (and, for a granted permission with a stale flag, clears) its
  stored flags. Safe on every screen entry; `observe` instead of polling it.
- **`request`** shows the system UI — the dialog, the Settings screen, the role chooser — and returns
  the status once the user has answered it or come back from it. When the current status shows no
  UI (`Granted`, `PermanentlyDenied`, `Restricted`, `Unavailable`, and `Limited` where the platform has
  nothing to show) it returns that status at once. The exception is an Android runtime permission that
  reads `PermanentlyDenied` (here and in the batch form): the system is still asked, because "Ask every
  time" in settings reads the same. Asking may show nothing; the status then stays `PermanentlyDenied` and
  nothing new is stored. A grant or a refusal made in the dialog is recorded as usual. So call `request`
  on a user's action, never from a resume: even a silent answer may pause and resume the activity, and a
  request made on each resume repeats without end. On Android, system UI is put on screen only while
  an activity of the app is resumed; a request made in between - just after a previous answer, or
  before the first resume - waits up to a second for one.
- **`request(permissions)`** — one entry per distinct permission, in iteration order. On Android every
  runtime permission that can still prompt shares one system dialog; background location and
  background body sensors never join it. Entries that stand for one Android permission on the
  running API level (a Bluetooth scan below API 31 is location) are one request with one answer, so
  the user is never asked the same thing twice in a call. A batch waits for an activity at most once
  (when the app is in the background after a refusal), not once per permission. Everything else is
  requested in order, one at a time. On iOS every status in the returned map is read after the last
  prompt of the batch, so an entry that a later prompt changed is answered with its final status (with
  `temporaryFullAccuracyPurposeKey` set, `request(listOf(LocationBackground, Location))` from "always"
  with approximate location answers both `Granted` once the user accepts the accuracy prompt). With the key set, such a batch from
  `NotDetermined` can show the accuracy prompt right after the location prompt when that one ends under an approximate grant,
  because `Location`, listed second, is `Limited` by then; a single `request(Location)` from `NotDetermined` stops at `Limited`.
- **Requests are serialized.** A request made while another is in flight — through the same
  controller — waits for it, so two prompts never overlap. On Android that includes a request
  cancelled while its system dialog is still up: the dialog cannot be taken back, so the next request
  waits (at most 30 seconds, and its own cancellation ends the wait at once) until that dialog is
  answered, then shows its own. If the dialog is still up after that, the request fails like a refused
  launch: nothing shown, the status returned unchanged, and so do the requests after it, at once and
  without a call to the host, until that dialog is answered. On iOS the queue is freed the moment the caller
  is cancelled, and the answer to the abandoned prompt is ignored by the next request: iOS lines up its
  own prompts, so the next request raises its prompt at once and the system shows it after the first.
- **`observe`** emits the current status on collection, then each *different* status: on every
  activity resume on Android, every time the app becomes active on iOS, and after every request
  through the same controller that asked Android for a permission it depends on: the entry itself,
  the entry it stands for on this API level, or another catalog entry asking for the same Android
  permission (a `Runtime(name)` is re-read only at the next resume). It never shows UI.
- **`openSettings`** opens the most specific system screen for `permission`: a special access's own
  page, the app's notification page for `Notifications`, the default-apps screen for a role, and
  otherwise the app's details page. `true` means a screen was handed to the system, not that the user
  saw it or changed anything. `false` for a type the controller does not know.
- **`availability`** says whether the capability behind `permission` can be used right now, the grant
  aside: missing hardware, or a device service that is off. No UI, never throws. A platform read that
  fails reads `Available`. The matrix is in
  [`05-platform-notes.md`](05-platform-notes.md#availability).
- **`requestSurface`** says what `request` would put on screen while the status is `status`. It does not
  suspend and shows nothing. See [`05-platform-notes.md`](05-platform-notes.md#what-a-request-shows).
- **`mayPromptWhenPermanentlyDenied`** is `true` when `request` may still show a dialog although the
  status reads `PermanentlyDenied` (for a flow and for decorators, not for a button's label, since it
  also covers a real permanent denial): an Android runtime permission asked in a dialog over the app (not
  one answered on a settings screen, such as background location from API 30, and not a background one
  whose foreground permission is missing). `false` on iOS and for roles, special accesses, device admins
  and the notification switch. `requestSurface` still answers `None` for `PermanentlyDenied`.
- **`openServiceSettings`** opens the screen that turns `service` on; `true` means what it means for
  `openSettings`. On iOS, `Location` opens the app's page (the only public link) and `Bluetooth`
  returns `false`.
- **Nothing throws** for a platform failure — a missing activity, a launcher that cannot fire, a
  screen no app handles — it arrives as a status or as `false`, and is logged. A platform read that
  throws (the notification switch, a policy or rationale lookup, a protection-level lookup) reads as
  the status it would have when the platform cannot tell, and is logged once.
- **Cancellation.** Cancelling the coroutine that called `request` abandons the *result*, not the
  system UI: the user's answer still reaches the OS, nothing is recorded for an unanswered dialog, and
  the next `check` sees what happened. A dialog still waiting to be posted to the main thread when
  the caller is cancelled (Android, caller off the main thread) is not shown at all.
- **Callers on any thread.** On Android a request for a special access subscribes to the activity's
  resume and opens the Settings screen on the main thread, so a caller on `Dispatchers.Default` or `IO`
  returns only once the user is back, never early because of a late resume notification. "Back" is the
  first resume of an activity of the app after the screen opened: with several windows of the app on
  screen, a window beside Settings that is recreated counts, and the request then returns the status
  unchanged (`observe` sees the user's choice at the next resume). A caller on
  `Dispatchers.Main.immediate` that requests again right after an answer gets its dialog: the
  controller waits for the resume that follows the answer before it launches. `observe`
  subscribes to request results before it first reads the status, so a request that resolves in between
  is not missed.

## Availability types

```kotlin
public enum class DeviceService { Location, Bluetooth, Nfc }

public sealed interface PermissionAvailability {
    public data object Available : PermissionAvailability
    public data object HardwareAbsent : PermissionAvailability
    public data class ServiceDisabled(
        public val service: DeviceService,
        public val canOpenSettings: Boolean,
        public val readsAsRefusal: Boolean = false,
    ) : PermissionAvailability
    public data class NotificationChannelDisabled(public val groupBlocked: Boolean) : PermissionAvailability
}

public enum class RequestSurface { SystemDialog, SystemScreen, None }
```

`canOpenSettings` says whether `openServiceSettings` has a screen for the service. `readsAsRefusal`
says the platform reports the grant as refused (or leaves it undetermined) and cannot grant it while the service
is off, as iOS does for location: a `PermanentlyDenied` read meanwhile says nothing about the user's choice, so a
flow with the grant missing reports the service instead of asking, even under `AvailabilityHandling.Ignore`. Only
the iOS controller sets it, for `Location` and `LocationBackground`. `DeviceService` can grow in a minor release;
`RequestSurface` does not grow.

A decorator around a real controller must forward `availability`, `requestSurface`, `mayPromptWhenPermanentlyDenied` and `openServiceSettings`
(`by delegate` does). Their default bodies are right only for a controller that knows nothing of the device: with
them a flow announces a system screen as a dialog, and reads a switched-off Location Services on iOS as the
user's refusal.

## Explanation types

```kotlin
public sealed interface ExplanationMoment {
    public data object BeforeFirstRequest : ExplanationMoment
    public data object AfterRefusal : ExplanationMoment
    public data object SettingsOnly : ExplanationMoment
    public data class StillMissingAfterSettings(public val trip: ExplanationMoment) : ExplanationMoment
    public data object BeforeSettingsScreen : ExplanationMoment
    public data object PartialGrant : ExplanationMoment
    public data object Restricted : ExplanationMoment
    public data class ServiceDisabled(public val service: DeviceService) : ExplanationMoment
    public data object HardwareAbsent : ExplanationMoment
    public data class NotificationChannelDisabled(public val groupBlocked: Boolean) : ExplanationMoment
}

public enum class ExplanationNext { SystemDialog, SystemScreen, AppSettings, ServiceSettings, None }
public enum class AfterRefusalExplanation { Always, WhenAdvised, Never }
public enum class AvailabilityHandling { Explain, End, Ignore }

public data class ExplanationPolicy(
    public val beforeFirstRequest: Boolean = false,
    public val afterRefusal: AfterRefusalExplanation = AfterRefusalExplanation.WhenAdvised,
    public val settingsOnly: Boolean = true,
    public val stillMissingAfterSettings: Boolean = false,
    public val beforeSettingsScreen: Boolean = true,
    public val partialGrant: Boolean = false,
    public val restricted: Boolean = false,
    public val serviceDisabled: AvailabilityHandling = AvailabilityHandling.Ignore,
    public val hardwareAbsent: AvailabilityHandling = AvailabilityHandling.End,
    public val notificationChannelDisabled: AvailabilityHandling = AvailabilityHandling.Ignore,
)

public sealed interface NotGrantedReason {
    public data object RefusedInSystemUi : NotGrantedReason
    public data class Declined(public val at: ExplanationMoment) : NotGrantedReason
    public data object PermanentlyDenied : NotGrantedReason
    public data class StillMissingAfterSettings(public val trip: ExplanationMoment) : NotGrantedReason
    public data object PartialOnly : NotGrantedReason
    public data object Restricted : NotGrantedReason
    public data object HardwareAbsent : NotGrantedReason
    public data class ServiceDisabled(public val service: DeviceService) : NotGrantedReason
    public data class NotificationChannelDisabled(public val groupBlocked: Boolean) : NotGrantedReason
    public data object Unavailable : NotGrantedReason
    public data object SettingsUnavailable : NotGrantedReason
}
```

`ExplanationMoment`, `ExplanationNext` and `NotGrantedReason` can grow in a minor release. What each moment and reason
means, and what to offer, is in the [guide](03-guide.md#handling-each-state). A policy switch that is
`false` ends the flow at the matching reason, or lets it ask straight away where asking is what is left:
`beforeFirstRequest`, `afterRefusal` and `beforeSettingsScreen` request, `settingsOnly` ends at
`PermanentlyDenied`, `stillMissingAfterSettings` at `StillMissingAfterSettings`, `partialGrant` at
`Limited` (or `PartialOnly`), `restricted` at `Restricted`. `serviceDisabled`, `hardwareAbsent` and
`notificationChannelDisabled` choose between stopping, ending and not looking. The channel is looked at only
on a usable grant; its moment has `next = AppSettings`.

## `PermissionRequestFlow`

```kotlin
public class PermissionRequestFlow(
    public val permission: Permission,
    controller: PermissionController,
    public val policy: ExplanationPolicy = ExplanationPolicy(),
    public val requiresFullAccess: Boolean = false,
) {
    public val state: StateFlow<PermissionFlowState>

    public suspend fun start(): PermissionFlowState
    public suspend fun explanationAccepted(): PermissionFlowState
    public fun explanationDeclined(): PermissionFlowState
    public suspend fun refresh(): PermissionFlowState
    public fun reset(): PermissionFlowState
    public fun restore(saved: PermissionFlowState): PermissionFlowState
}
```

Construction asks the OS nothing; `state` starts at `Idle`. Each method returns the state it
reached. `requiresFullAccess` makes a `Limited` grant insufficient: the flow ends at
`NotGranted(PartialOnly)`.

**What the flow reads.** `check`, `availability` and `requestSurface`. The first row that matches is the
obstacle:

| Condition | Obstacle |
|---|---|
| status `Unavailable` | unavailable |
| hardware absent (unless the policy ignores it) | hardware |
| status `Restricted` | restricted |
| a service off, status usable or `PermanentlyDenied` (unless ignored; never ignored for a `PermanentlyDenied` the service itself produces) | service |
| notification channel or its group off, status usable (unless ignored) | channel |
| status `Granted` | none |
| status `Limited` | partial grant |
| status `PermanentlyDenied`, or nothing would show | settings only |
| a request would open a system screen | settings screen |
| status `NotDetermined` | first request |
| status `Denied` | refused once |

**The transition table** — every row is pinned by a test:

| From | Event | To |
|---|---|---|
| `Requesting` | any method | unchanged |
| any other but `AwaitingReturnFromSettings` | `start()` | what the fresh read decides; a request goes to `Requesting`, then the answer |
| `AwaitingExplanation(StillMissingAfterSettings)` | `start()`, the same obstacle | the same question |
| `AwaitingReturnFromSettings` | `start()` | as `refresh()`, except that where a request is what is left it is made |
| `AwaitingReturnFromSettings(SettingsOnly)` | `start()` / `refresh()`, still settings only, `PermanentlyDenied` and `mayPromptWhenPermanentlyDenied` | `Requesting(SystemDialog)`, then the answer; `PermanentlyDenied` again is still missing after settings |
| that `Requesting` | caller cancelled, or the controller throws | still missing after settings, per the policy; the exception reaches the caller |
| any but `Requesting` | `start()` that would end at `NotGranted(PermanentlyDenied)`, and `mayPromptWhenPermanentlyDenied` | `Requesting(SystemDialog)`, then the answer |
| `AwaitingExplanation` | `explanationAccepted()`, the obstacle changed | what the fresh read decides |
| `AwaitingExplanation`, next `SystemDialog` / `SystemScreen` | `explanationAccepted()` | `Requesting`, then the answer |
| `AwaitingExplanation`, next `AppSettings` / `ServiceSettings` | `explanationAccepted()` | `AwaitingReturnFromSettings`, and the screen is opened; if it cannot be, `NotGranted(SettingsUnavailable)` |
| `AwaitingExplanation`, next `None` | `explanationAccepted()` | the ending of the moment |
| `AwaitingExplanation` | `explanationDeclined()` | the ending of the moment |
| `Requesting` | answer usable | `Granted` / `Limited`, or what a missing service or hardware decides |
| `Requesting` | answer `PermanentlyDenied` | as for "settings only", or for a service or hardware found missing |
| `Requesting` | answer `Restricted` / `Unavailable` | as for that obstacle |
| `Requesting(SystemDialog)` | answer refused or none | `NotGranted(RefusedInSystemUi)` |
| `Requesting(SystemScreen)` | answer refused or none | still missing after settings, per the policy |
| `Requesting(SystemDialog)` | caller cancelled, or the controller throws | `Idle`; the exception reaches the caller |
| `Requesting(SystemScreen)` | caller cancelled, or the controller throws | `AwaitingReturnFromSettings(BeforeSettingsScreen)`; the exception reaches the caller |
| `AwaitingReturnFromSettings` | `refresh()`, the same obstacle | `AwaitingExplanation(StillMissingAfterSettings)` or `NotGranted(StillMissingAfterSettings)`; a partial grant rests at `Limited` unless full access is required |
| `AwaitingReturnFromSettings` | `refresh()`, otherwise | what the fresh read decides; `Idle` where that would be a request |
| `AwaitingExplanation` | `refresh()`, the same obstacle | unchanged |
| `AwaitingExplanation` | `refresh()`, the obstacle changed | what the fresh read decides; `Idle` where that would be a request |
| `Idle` | `refresh()`, usable and nothing blocks it | `Granted` / `Limited` (`NotGranted(PartialOnly)` if full access is required), else unchanged |
| `Granted` / `Limited` | `refresh()` | the current grant; `Idle` if revoked or blocked |
| `NotGranted` | `refresh()` | `Granted` / `Limited` if now usable; `Idle` if the reason was a fact (`Restricted`, `HardwareAbsent`, `ServiceDisabled`, `NotificationChannelDisabled`, `Unavailable`) that no longer holds; else unchanged |
| any but `Requesting` | `reset()` | `Idle` |
| `Idle` | `restore(saved)` | `saved` |

The **ending** of a moment is `Limited` (or `NotGranted(PartialOnly)`) for a partial grant, the fact
itself (`Restricted`, `HardwareAbsent`, `ServiceDisabled`) where `next` is `None`, and
`NotGranted(Declined(moment))` otherwise.

Any method that does not apply to the current state is a **no-op returning the unchanged state**. If a
read of the platform throws, or its caller is cancelled during it, the state is unchanged and the
exception reaches the caller.

**Concurrency.** Every transition that follows a suspension publishes only if the state is still the one
it started from, so a stale result never overwrites a newer state: the newer one wins and is what the
call returns. One exception serves the user: when a `refresh()` returns the flow to `Idle` while
`start()` or `explanationAccepted()` is reading, the tap is not lost; it reads again and goes on. A
double-tapped button asks once. `refresh()` shows system UI only for the one request on the return from
settings (the table above). The flow holds no platform
resource.

## `PermissionFlowState`

```kotlin
public sealed interface PermissionFlowState {
    public data object Idle : PermissionFlowState
    public data class Requesting(public val surface: RequestSurface) : PermissionFlowState
    public data class AwaitingExplanation(
        public val moment: ExplanationMoment,
        public val next: ExplanationNext,
    ) : PermissionFlowState
    public data class AwaitingReturnFromSettings(public val trip: ExplanationMoment) : PermissionFlowState
    public data object Granted : PermissionFlowState
    public data object Limited : PermissionFlowState
    public data class NotGranted(public val reason: NotGrantedReason) : PermissionFlowState

    public companion object {
        public fun fromSavedString(value: String): PermissionFlowState?
    }
}

public fun PermissionFlowState.toSavedString(): String
```

`toSavedString` is a stable, versioned string for saved instance state. `Requesting(SystemDialog)` is
saved as `Idle`, `Requesting(SystemScreen)` as `AwaitingReturnFromSettings(BeforeSettingsScreen)`.
`fromSavedString` returns `null` for any string `toSavedString` did not produce. No state carries text.

## Android factory

```kotlin
public fun createPermissionController(
    context: Context,
    storage: KeyValueStorage,
    activityAccess: ActivityAccess = createActivityAccess(context.applicationContext as Application),
    host: PermissionRequestHost = ActivityResultPermissionRequestHost(activityAccess),
    systemScreenLauncher: SystemScreenLauncher = SystemScreenLauncher.callerTask(activityAccess),
    config: AndroidPermissionConfig = AndroidPermissionConfig(),
    logger: Logger = NoopLogger,
): PermissionController
```

Every collaborator but `context` and `storage` has a default:

- **`context`** — only its application context is retained.
- **`storage`** — where the two flags per permission live; `createKeyValueStorage(context)` from
  `kmptoolkit-storage`. The flags are not secret.
- **`activityAccess`** — the resumed activity the rationale is asked of and screens are opened from.
  The default tracker must be created before the first activity resumes, so build the controller in
  `Application.onCreate` — or pass the `ActivityAccess` your app already owns (typically narrowed with
  `isTracked`). Every controller built without one shares one tracker per `Application`.
- **`host`** — shows the permission dialog and the screens that answer with a result. The default
  needs no wiring; see `ActivityResultPermissionRequestHost` below.
- **`systemScreenLauncher`** — how a Settings screen opens. The default puts it on your task from the
  resumed activity when called on the main thread, and in a task of its own otherwise. A kiosk passes
  `SystemScreenLauncher.SeparateTask` or a launcher around it — see the
  [guide](03-guide.md#a-kiosk-lock-task-app).
- **`config`** — see `AndroidPermissionConfig`.
- **`logger`** — where an undeclared permission, a dialog that could not be shown, an unreadable flag
  and a launcher failure are reported. A flag the storage cannot read, write or remove is treated as
  not set by the controller that met the failure (another controller over the same storage is the
  exception, below) and logged as a warning once per permission (or flag) for the controller's lifetime, so a
  storage that is down is visible without a line on every check. A refusal flag that could not be removed
  when the permission was granted is remembered by the controller, read as absent and removed again at
  the next read, so a later system reset reads as if never refused; a refusal made after that is recorded
  as usual. If the process dies before the storage recovers, the flags can be read again until the next
  check that sees the permission granted removes them.

  That memory belongs to the one controller, not to the storage. A second controller over the same
  storage (a controller per screen, or another process of the app) does not know the removal failed:
  when the storage failed at the one check that saw the permission granted, the system then reset the
  permission, and the second controller is asked next, it reads the stale flags as a real refusal and
  answers `PermanentlyDenied` (a way to Settings) where the platform would still show its dialog. It
  heals the moment any controller over that storage next checks the permission granted or reads it
  again after the storage recovers (the controller that met the failure then removes the flags for
  everyone). Use one controller per storage, or accept this window.

### `AndroidPermissionConfig` (Android only)

```kotlin
public data class AndroidPermissionConfig(public val keyPrefix: String? = null)
```

The prefix of the stored flags' keys. `null` — the default — resolves at construction to
`"<your application id>.kmptoolkit.permission"`, the same as 2.x's `PermissionConfig`, so 2.x flags
are read unchanged. A blank prefix throws `IllegalArgumentException`.

### `PermissionScreen` (Android only)

```kotlin
public data class PermissionScreen(public val permission: Permission) : SystemScreenKind
```

The `SystemScreenKind` of every request the controller hands its `SystemScreenLauncher` — a special
access's screen, and every screen `openSettings` opens. Equal when it names the same permission, so a
launcher can match `PermissionScreen(AndroidPermission.Overlay)`, or any of them with
`is PermissionScreen`.

### `ServiceSettingsScreen` (Android only)

```kotlin
public data class ServiceSettingsScreen(public val service: DeviceService) : SystemScreenKind
```

The kind of the request `openServiceSettings` hands the `SystemScreenLauncher`. For `Location` the
candidate is the location settings screen; for `Bluetooth` the in-place "turn on Bluetooth" prompt
(`BluetoothAdapter.ACTION_REQUEST_ENABLE`) and then the Bluetooth settings screen; for `Nfc` the
in-place NFC panel (`Settings.Panel.ACTION_NFC`, Android 10+) and then the NFC settings screen.

## `PermissionRequestHost` (Android only)

```kotlin
public interface PermissionRequestHost {
    public fun launch(androidPermissions: List<String>, onResult: (Map<String, Boolean>) -> Unit): Boolean
    public fun launchForResult(intent: Intent, onResult: (resultCode: Int) -> Unit): Boolean
}
```

What shows the system UI. `launch` shows one permission dialog for every string in
`androidPermissions` (`RequestMultiplePermissions`) and reports each answer; an empty map means the
request was interrupted without an answer, and nothing is recorded. `launchForResult` starts `intent`
for a result (`StartActivityForResult`) and reports its result code — roles and device admins use it.

For both: return `false` if nothing could be shown, and then never call `onResult`; return `true`
and call `onResult` **exactly once**. The controller always calls the host on the main thread.

### `ActivityResultPermissionRequestHost` (Android only)

```kotlin
public class ActivityResultPermissionRequestHost(
    activityAccess: ActivityAccess,
    logger: Logger = NoopLogger,
) : PermissionRequestHost
```

The default host. It launches from the `ComponentActivity` `activityAccess` reports as resumed,
through that activity's `ActivityResultRegistry`, and re-registers on each activity that resumes
while a request is pending — so the answer reaches the waiting request even when the activity was
recreated meanwhile (not across process death). One request at a time (a request whose activity is finished, not recreated, ends as interrupted — an empty answer — so it cannot block the next one): a launch while another is
pending returns `false`. A launch returns `false` with no resumed activity, or one that is not a
`ComponentActivity`. Holds no activity.

## iOS factory

```kotlin
public fun createPermissionController(
    options: IosPermissionOptions = IosPermissionOptions(),
    logger: Logger = NoopLogger,
): PermissionController
```

No context, no activity, no storage. Answers for every `CommonPermission` and `IosPermission`; any
other type is `Unavailable`. A permission whose `Info.plist` purpose string is missing is
`Unavailable`, a request shows nothing, and the missing key is logged once.
Throws `IllegalStateException` naming the key when `options.temporaryFullAccuracyPurposeKey` is set
and is not in `NSLocationTemporaryUsageDescriptionDictionary`, so the error shows up when the
controller is created and `request` keeps its promise that nothing throws.

### `IosPermissionOptions` and `IosNotificationOption` (iOS only)

```kotlin
public data class IosPermissionOptions(
    public val notificationOptions: Set<IosNotificationOption> = setOf(Alert, Badge, Sound),
    public val temporaryFullAccuracyPurposeKey: String? = null,
    public val alarmAuthorization: IosAlarmAuthorization? = null,
)

public enum class IosNotificationOption { Alert, Badge, Sound, Provisional, CriticalAlert }
```

What a `Notifications` request asks iOS for, as `UNAuthorizationOptions`. With `Provisional`, iOS
grants quiet delivery without a prompt and the status is `Limited`; a request from `Limited` leaves
`Provisional` out, so it shows the full prompt. `CriticalAlert` needs an entitlement from Apple. An
empty set throws `IllegalArgumentException`.

`temporaryFullAccuracyPurposeKey` is a key of the `Info.plist` entry
`NSLocationTemporaryUsageDescriptionDictionary`. When it is set, `request(CommonPermission.Location)`
from `Limited` (the user chose approximate location) asks iOS for temporary full accuracy under that
key, as Android offers the precise upgrade, and returns the new status. When it is `null` (the
default) such a request returns `Limited` at once, as in 4.x. A blank key throws
`IllegalArgumentException`; a key absent from `Info.plist` makes `createPermissionController` throw
`IllegalStateException` naming it.

`alarmAuthorization` answers [`IosPermission.Alarms`](#iosalarmauthorization-ios-only); `null` (the
default) makes that entry `Unavailable`.

Each new parameter is added last, so existing Kotlin calls compile unchanged, but the constructor and
`copy` signatures change with it (in 6.0 for the purpose key, in 8.0 for `alarmAuthorization`): code
compiled against an earlier version must be recompiled, and Swift code that calls the initializer must
pass the new argument (Kotlin default arguments are not exported to Swift).

### `IosAlarmAuthorization` (iOS only)

```kotlin
public interface IosAlarmAuthorization {
    public suspend fun status(): IosAlarmAuthorizationStatus
    public suspend fun request(): IosAlarmAuthorizationStatus
}

public enum class IosAlarmAuthorizationStatus { NotDetermined, Denied, Authorized }
```

The app's two AlarmKit calls behind `IosPermission.Alarms`: `AlarmManager.authorizationState` and
`AlarmManager.requestAuthorization()`. AlarmKit has a Swift API only, so this module links neither it nor
any Swift code — see [the guide](03-guide.md#alarms-ios-26).

| Situation | `check` | `request` |
|---|---|---|
| below iOS 26, no `NSAlarmKitUsageDescription`, or `alarmAuthorization` is `null` | `Unavailable` | `Unavailable`, `request()` is not called |
| `NotDetermined` | `NotDetermined` | calls `request()`, returns its answer |
| `Denied` | `PermanentlyDenied` | the same, `request()` is not called |
| `Authorized` | `Granted` | the same, `request()` is not called |
| `status()` throws | `Unavailable`, logged once | `Unavailable`, `request()` is not called |
| `request()` throws | — | logged; what `status()` reads now |

A `CancellationException` thrown by either function while the caller is not cancelled (a timeout inside the
implementation) is handled like any other exception; a cancellation of the caller is passed on. Below iOS 26
neither function is called. An empty or blank `NSAlarmKitUsageDescription` counts as missing.

### `requestTemporaryFullAccuracy` (iOS only)

```kotlin
public suspend fun requestTemporaryFullAccuracy(purposeKey: String): PermissionStatus
```

Asks iOS for full location accuracy until the app's session ends, under `purposeKey`, a key of
`NSLocationTemporaryUsageDescriptionDictionary`.

| Situation | Result |
|---|---|
| `purposeKey` is not a key of the dictionary in `Info.plist` | throws `IllegalStateException` naming the key, **in every status**: the key is validated before the status is read |
| the `Location` status is not `Limited` (`Granted`, `NotDetermined`, `PermanentlyDenied`, `Restricted`) | that status, with no prompt |
| `Limited`, the user accepts | `Granted` (while full accuracy lasts) |
| `Limited`, the user declines | `Limited` |

The status read is the system's own: unlike `PermissionController.check`, which reports `Unavailable`
when `NSLocationWhenInUseUsageDescription` is missing, this function does not look at it and reads
`NotDetermined`, because nothing can be granted without it. Suspends while the
prompt is on screen; a caller that is cancelled meanwhile stops waiting and the library lets go of
the request (whether iOS keeps the prompt on screen is up to the system). Not part of `PermissionController`, because only iOS has the asymmetry; shared code sets
`IosPermissionOptions.temporaryFullAccuracyPurposeKey` and keeps calling `request`. It is **not
serialized** with a `PermissionController`'s requests (those never overlap each other): two concurrent
calls, or one racing `controller.request(CommonPermission.Location)`, each ask iOS, and how iOS treats
overlapping requests is not observed. When the app has a controller, prefer
`temporaryFullAccuracyPurposeKey` and `request`.

### `presentLimitedPhotoLibraryPicker` (iOS only)

```kotlin
public suspend fun presentLimitedPhotoLibraryPicker(from: UIViewController): Boolean
```

Presents the system's limited-library picker from `from`, so the user can change which photos a
`Limited` `PhotoLibrary` grant covers, and suspends until it is dismissed. `false`, showing nothing,
when the photo library is not limited.

## `kmptoolkit-permission-testing`

Package `io.github.jamal_wia.kmptoolkit.permission.testing`.

```kotlin
public class FakePermissionController(
    defaultStatus: PermissionStatus = PermissionStatus.NotDetermined,
) : PermissionController {
    public var defaultStatus: PermissionStatus
    public val checks: List<Permission>
    public val requests: List<Permission>
    public val batchRequests: List<List<Permission>>
    public val openedSettings: List<Permission>
    public var settingsAvailable: Boolean
    public var holdRequests: Boolean
    public var defaultAvailability: PermissionAvailability
    public val availabilityChecks: List<Permission>
    public val openedServiceSettings: List<DeviceService>
    public var serviceSettingsAvailable: Boolean
    public fun setAvailability(permission: Permission, availability: PermissionAvailability)
    public fun setRequestSurface(permission: Permission, surface: RequestSurface)
    public fun setStatus(permission: Permission, status: PermissionStatus)
    public fun scriptRequest(permission: Permission, outcome: PermissionStatus)
    public fun clearRecordings()
}
```

See [`06-testing.md`](06-testing.md).
