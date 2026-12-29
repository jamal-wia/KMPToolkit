# kmptoolkit-permission — Platform notes

What you must declare, what each entry maps to, and — the part worth reading before you design a
screen — where the two platforms genuinely do not agree.

## What you must declare

This module declares **no** Android permission in its own manifest. That is a repository-wide rule
([`../01-architecture.md`](../01-architecture.md#android-manifests)) and it matters most here: a
permission library that merged `CAMERA` into every consumer's manifest would hand apps a Play Store
declaration to justify and users a permission on the listing, for a capability they may never use.
An `androidHostTest` asserts the merged manifest against a real `PackageManager` to keep it honest.

So each permission you intend to request is yours to declare, on both platforms. A missing
declaration reads `Unavailable`, a request shows nothing, and the controller logs, once, which
declaration is missing — on Android because the dialog would never appear, on iOS because the OS
would terminate the app at the request.

### Common permissions

| `CommonPermission` | Android `<uses-permission>` | iOS `Info.plist` key |
|---|---|---|
| `Notifications` | `POST_NOTIFICATIONS` (API 33+) | none |
| `Microphone` | `RECORD_AUDIO` | `NSMicrophoneUsageDescription` |
| `Camera` | `CAMERA` | `NSCameraUsageDescription` |
| `Location` | `ACCESS_FINE_LOCATION` **and** `ACCESS_COARSE_LOCATION` | `NSLocationWhenInUseUsageDescription` |
| `LocationBackground` | `ACCESS_BACKGROUND_LOCATION` (API 29+), plus the two above | `NSLocationAlwaysAndWhenInUseUsageDescription`, plus the one above, and the `location` background mode if you use it |
| `AudioLibrary` | `READ_MEDIA_AUDIO` (API 33+) and `READ_EXTERNAL_STORAGE` with `android:maxSdkVersion="32"` | `NSAppleMusicUsageDescription` |
| `PhotoLibrary` | `READ_MEDIA_IMAGES` and/or `READ_MEDIA_VIDEO` (API 33+), `READ_MEDIA_VISUAL_USER_SELECTED` (API 34+, for partial access), `READ_EXTERNAL_STORAGE` with `android:maxSdkVersion="32"` | `NSPhotoLibraryUsageDescription` |
| `PhotoLibraryAdd` | `WRITE_EXTERNAL_STORAGE` with `android:maxSdkVersion="28"` | `NSPhotoLibraryAddUsageDescription` |
| `Contacts` | `READ_CONTACTS`, and `WRITE_CONTACTS` if you write | `NSContactsUsageDescription` |
| `Calendar` | `READ_CALENDAR` and `WRITE_CALENDAR` | `NSCalendarsFullAccessUsageDescription` (iOS 17+) and `NSCalendarsUsageDescription` (below) |
| `CalendarWriteOnly` | `WRITE_CALENDAR` | `NSCalendarsWriteOnlyAccessUsageDescription` (iOS 17+) and `NSCalendarsUsageDescription` (below) |
| `MotionActivity` | `ACTIVITY_RECOGNITION` (API 29+) | `NSMotionUsageDescription` |
| `BluetoothConnect` | `BLUETOOTH_CONNECT` (API 31+) and `BLUETOOTH` with `android:maxSdkVersion="30"` | `NSBluetoothAlwaysUsageDescription` |
| `BluetoothScan` | `BLUETOOTH_SCAN` (API 31+) **with `android:usesPermissionFlags="neverForLocation"`**; below API 31 `BLUETOOTH` and `BLUETOOTH_ADMIN` with `android:maxSdkVersion="30"`, plus the two `Location` permissions | `NSBluetoothAlwaysUsageDescription` |
| `BluetoothAdvertise` | `BLUETOOTH_ADVERTISE` (API 31+) | `NSBluetoothAlwaysUsageDescription` |
| `NotificationChannel(id)` | as `Notifications` | none |
| `Nfc` | `NFC` | `NFCReaderUsageDescription`, plus the NFC tag reading entitlement |

All Android names are `android.permission.*`. Where a row lists several Android strings, the
controller asks only for the ones your manifest declares — `Contacts` without `WRITE_CONTACTS` asks for
reading alone — and reads `Unavailable` only when none is declared.

For Bluetooth scanning the declaration is the whole difference between a scan that finds devices and
one that finds nothing:

```xml
<!-- Drop the maxSdkVersion on the two location lines if the app also requests Location. -->
<uses-permission android:name="android.permission.BLUETOOTH_SCAN"
    android:usesPermissionFlags="neverForLocation" />
<uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" android:maxSdkVersion="30" />
```

**Temporary full accuracy on iOS (optional).** To offer the upgrade from approximate to full location
([`03-guide.md`](03-guide.md#temporary-full-accuracy-ios)), add a purpose string to the
`NSLocationTemporaryUsageDescriptionDictionary` dictionary of `Info.plist`, under the key you pass as
`IosPermissionOptions.temporaryFullAccuracyPurposeKey` or to `requestTemporaryFullAccuracy`. iOS
terminates an app that asks under a key the dictionary lacks, so the controller checks when it is
created, and the function checks before it reads any status; both throw `IllegalStateException`
naming the key. Nothing is needed on Android, where `Location` already asks for fine and coarse in
one dialog.

### Android-only permissions

| `AndroidPermission` | `<uses-permission>` |
|---|---|
| `NearbyWifiDevices` | `NEARBY_WIFI_DEVICES` (API 33+), with `android:usesPermissionFlags="neverForLocation"` unless you derive location; below API 33 the two `Location` permissions |
| `LocalNetwork` | `ACCESS_LOCAL_NETWORK` (API 37+, apps targeting 37+) |
| `BodySensors` | `BODY_SENSORS` with `android:maxSdkVersion="35"`, and `android.permission.health.READ_HEART_RATE` (API 36+) |
| `BodySensorsBackground` | `BODY_SENSORS_BACKGROUND` with `android:maxSdkVersion="35"`, and `android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND` (API 36+), plus the `BodySensors` ones |
| `Runtime(name)` | `name` |
| special accesses | see [Special accesses](#special-accesses) |
| `Role(name)` | none, but the app must qualify for the role — a `HOME` activity for `Role.Home`, the SMS components for the SMS role |
| `DeviceAdmin(component)` | a `DeviceAdminReceiver` declared with `BIND_DEVICE_ADMIN` and its policies XML |
| `AccessibilityService(component)` | an `AccessibilityService` declared with `BIND_ACCESSIBILITY_SERVICE` |

### iOS-only permissions

| `IosPermission` | `Info.plist` key |
|---|---|
| `Tracking` | `NSUserTrackingUsageDescription` |
| `SpeechRecognition` | `NSSpeechRecognitionUsageDescription` |
| `Reminders` | `NSRemindersFullAccessUsageDescription` (iOS 17+) and `NSRemindersUsageDescription` (below) |
| `FocusStatus` | `NSFocusStatusUsageDescription`, and the Communication Notifications capability |
| `Alarms` | `NSAlarmKitUsageDescription` (iOS 26+) |

**App Store review looks at what the binary links, not at what it calls.** Linking this module links
CoreLocation, CoreBluetooth, MediaPlayer, Photos, Contacts, EventKit, CoreMotion,
AppTrackingTransparency, Speech and Intents into your iOS app even if you only ever request the
microphone (AlarmKit is not among them: the app supplies that call), and App Store Connect has been
known to ask for the matching purpose strings on the strength of that alone. If it does, add the
strings — they are shown only if a request is made.

## Availability

`availability(permission)` reads what the grant does not say. Every entry not listed, every
`AndroidPermission` except `NearbyWifiDevices`, and every `IosPermission`, is `Available`.

| Entry | Android | iOS |
|---|---|---|
| `Location`, `LocationBackground` | no `FEATURE_LOCATION`: `HardwareAbsent`; location services off: `ServiceDisabled(Location, canOpenSettings = true)` | Location Services off: `ServiceDisabled(Location, canOpenSettings = true, readsAsRefusal = true)` |
| `Camera` | no `FEATURE_CAMERA_ANY`: `HardwareAbsent` | no video capture device (the Simulator): `HardwareAbsent` |
| `Microphone` | no `FEATURE_MICROPHONE`: `HardwareAbsent` | always `Available` |
| `BluetoothConnect` | no `FEATURE_BLUETOOTH` or no adapter: `HardwareAbsent`; radio off: `ServiceDisabled(Bluetooth, true)` | once Bluetooth is authorized (see below): powered off: `ServiceDisabled(Bluetooth, false)`; unsupported: `HardwareAbsent` |
| `BluetoothAdvertise` | as `BluetoothConnect`, but `FEATURE_BLUETOOTH_LE` | as `BluetoothConnect` |
| `BluetoothScan` | as `BluetoothConnect`; below API 31 location services off also count | as `BluetoothConnect` |
| `MotionActivity` | `Available` | no motion hardware (the Simulator): `HardwareAbsent` |
| `NearbyWifiDevices` | API 28 to 32: location services off: `ServiceDisabled(Location, true)` | — |
| `NotificationChannel(id)` | API 28+ group switched off: `NotificationChannelDisabled(groupBlocked = true)`; API 26+ channel switched off: `NotificationChannelDisabled(false)`; below API 26, or no such channel (logged once): `Available` | always `Available` |
| `Nfc` | no `FEATURE_NFC` or no adapter: `HardwareAbsent`; switched off: `ServiceDisabled(Nfc, true)` | no NFC reader (iPad, the Simulator): `HardwareAbsent` |

A platform read that throws reads `Available` and is logged once.

**Android, `BLUETOOTH` below API 31.** Reading whether the radio is on needs the install-time
`BLUETOOTH` permission below API 31; declare it (`android:maxSdkVersion="30"`, as in the table above).
Without it the radio reads `Available`. From API 31 the read needs nothing.

**iOS, Bluetooth.** Reading the radio takes a `CBCentralManager`, and creating one before authorization
would raise the prompt, so it is read only once Bluetooth is authorized and the purpose string is
present, with the power alert off and a one second cap. Before that, and if no answer arrives, it reads
`Available`. An app may not open the Bluetooth switch, so `canOpenSettings` is `false`.

**iOS, Location Services off.** iOS reports the location permission as refused (or leaves it
undetermined) while the services are off. The controller reports the service separately and marks it
`readsAsRefusal`, and a [`PermissionRequestFlow`](03-guide.md#services-switched-off-and-missing-hardware)
with the grant missing then reports the service instead of asking or sending the user to the app's page.
`openServiceSettings(Location)` opens the app's page: iOS has no public link to the system switch.

**Notification channels and NFC.** Neither read needs a permission. The channel is never created by this
module. Opening settings for a switched-off channel opens its page
(`ACTION_CHANNEL_NOTIFICATION_SETTINGS`); Android has no page for a group, so a switched-off group opens
the app's notification page. So does any channel value while the app may not post at all: the missing grant
is changed there.

**iOS, NFC.** The module does not link CoreNFC: it asks `NFCReaderSession.readingAvailable` at run time,
so an app that reads no tags carries no NFC framework. If the answer cannot be read it is `Available`
and logged once. The entitlement is not checked.

**Motion on iOS without the hardware.** `check` reads the real CoreMotion authorization (typically
`NotDetermined`), and `request` shows nothing. Check `availability` first: it reads `HardwareAbsent`.

## What a request shows

`requestSurface(permission, status)` answers `None` when the status cannot show anything.

- **Android, `SystemScreen`:** every special access and device admin; background location from API 30
  and background body sensors from API 33, for an app targeting API 30 or higher (an older one gets a
  dialog linking to Settings); any Health Connect permission (`BodySensors` included) from API 36.
  Battery-optimization exemption is reported as a screen although Android shows an alert.
- **Android, `None`:** a background permission without its foreground one (ask `Location`, or
  `BodySensors`, first); notifications for an app targeting below API 33 on API 33+, which the system
  asks about on its own terms.
- **Android, `SystemDialog`:** everything else that can prompt, roles included, and `Limited` (the dialog
  offers to widen it).
- **iOS:** `SystemDialog` where a prompt shows; from `Limited` only for `Notifications`, `Calendar`, and
  `Location` with `temporaryFullAccuracyPurposeKey`; otherwise `None`. A limited photo library or
  contacts list therefore leads to the app's settings page.

## Restrictions the controller cannot see

Android reports `Restricted` only for a permission revoked by device policy. A block set by Family Link
or a similar supervision tool looks like a refusal and reads as one.

## Android

### Where a runtime status comes from

`Context.checkSelfPermission` for granted, `PackageManager.isPermissionRevokedByPolicy` for
`Restricted`, `Activity.shouldShowRequestPermissionRationale` (asked of the resumed activity through
the `ActivityAccess`, never retained) for the rationale hint, and two persisted flags for the rest.

| Granted | Rationale | Asked | Refused before | Status |
|---|---|---|---|---|
| yes (or the limited subset) | — | — | — | `Granted` (or `Limited`); both flags cleared |
| no, revoked by policy | — | — | — | `Restricted` |
| no | `true` | — | — | `Denied(explainFirst = true)`; "refused before" is recorded |
| no | `false` | no | — | `NotDetermined` |
| no | `false` | yes | yes | `PermanentlyDenied`, or "Ask every time" (see below) |
| no | `false` | yes | no | `NotDetermined` — a dismissed dialog, which Android 11+ shows again (an asked entry written before 1.5.0 reads `PermanentlyDenied`) |
| no | no activity to ask | no | — | `NotDetermined` |
| no | no activity to ask | yes | — | `Denied(explainFirst = false)` — nothing permanent is concluded without an answer |

**"Ask every time"**, picked in system settings after a refusal (camera, microphone, location),
reports exactly what a permanent denial reports, so it reads `PermanentlyDenied`. `request` therefore
asks the system for a runtime permission in that state too: "Ask every time" shows the dialog, a
permanent denial is answered at once with nothing on screen. In the second case the status stays
`PermanentlyDenied` and nothing is stored.

The dialog's answer arrives just before the requesting activity is resumed. A request whose
continuation runs in that gap waits, up to a second, for the activity to be back before it reads the
rationale — otherwise a genuine first refusal would look like a dismissal.

**The one case no app can see:** a permission the user switched to "Don't allow" in system settings
before the app ever asked for it. Android then refuses without a dialog and without a rationale —
exactly what a dismissal looks like — so it reads `NotDetermined`, and requesting it returns at once.
Offer a way to settings from a screen whose request keeps coming back refused.

### The stored flags

Android cannot distinguish "never asked", "dismissed" and "permanently denied": all three report the
permission as not granted with `shouldShowRequestPermissionRationale() == false`. The only way to
tell them apart is to remember whether the dialog was ever shown, and whether the user ever refused
it there — which is why the Android factory takes a `KeyValueStorage`.

- Two entries per permission: `"<prefix>.asked.<id>"` and `"<prefix>.rationale.<id>"`, where `<id>` is
  the entry's `Permission.id` and `<prefix>` defaults to `"<your application id>.kmptoolkit.permission"`
  (configurable through `AndroidPermissionConfig`). Every id that existed in 2.x — `CAMERA`,
  `MEDIA_AUDIO`, … — is unchanged, so 3.0 reads 2.x's flags as they are.
- The `rationale` entry is written the first time Android asks for a rationale — which it does only
  after a refusal through the dialog — by `check` as well as by `request`, once per permission.
- The `asked` entry holds `dialog-shown`. Versions before 1.5.0 wrote `true` and recorded no
  refusals, so a `true` entry is read as they read it: with no rationale, `PermanentlyDenied`.
- Written **after** the dialog resolves with a refusal, never before. A dialog that could not be
  shown, or was interrupted without an answer, leaves no flag, so a host bug cannot turn a permission
  permanently denied.
- Cleared the moment the permission is granted (or limited), and **only when there is something to
  clear**: checking a granted permission with no flag stored performs no write.
- An entry that *is* another on an API level — `BluetoothScan` and `NearbyWifiDevices` below their
  API levels are `Location` there, background location below API 29 is `Location`, background body
  sensors below API 33 is `BodySensors` — reads and writes that entry's flags, so the two can never
  disagree.
- Entries that ask Android for the same permission string (or a subset of it) share what was learned: a
  refusal for good through `PhotoLibrary` reads as one through `AudioLibrary` below API 33, and through
  `Calendar` as one through `CalendarWriteOnly`, and the flags are cleared for those entries too when the
  permission is granted. The reverse direction is not mirrored (the full calendar
  can still show a dialog for the read string), and neither is a partial answer. A `Runtime(name)` you
  build for a string a catalog entry already covers keeps its own flags, so ask through one of the two.
  `observe` follows the same model: a request through one of these entries re-reads every observer of
  an entry that asks for at least one of the same strings (`AudioLibrary` and `PhotoLibrary` below
  API 33, `Calendar` and `CalendarWriteOnly`), so an observer is never behind `check` until the next
  resume. A `Runtime(name)` is not in the catalog and is re-read only at a resume.
- A role reuses the two keys: `asked` after its first refusal, `rationale` after its second.
  A role dialog interrupted by its activity finishing with it up records nothing: the default host
  tells an interruption from the user backing out. A host of your own has only a result code, so what it
  reports as `RESULT_CANCELED` counts as a refusal.
- Special accesses and device admins store nothing.

The flags are not a secret and need no encryption; a plain `createKeyValueStorage(context)` is the
right store.

### Common permissions on Android

- **`Notifications`** — `POST_NOTIFICATIONS` from API 33. Below it there is no runtime permission,
  and the entry reports whether the user has the app's notifications switched on
  (`NotificationManagerCompat.areNotificationsEnabled()`): `Granted`, or `PermanentlyDenied`, because
  settings is the only place that switch changes. A request shows nothing there. From API 33,
  `Granted` still does not mean every channel is on — channels are per-channel settings.
- **`Location`** — fine and coarse in **one** dialog, the only way Android 12+ shows the Precise /
  Approximate choice. Precise is `Granted`, approximate-only `Limited`, and a request from `Limited`
  shows the dialog again, which offers the upgrade.
- **`LocationBackground`** — on top of foreground location. Requested only once `Location` is usable:
  from API 30 Android refuses a background request without it, silently, and on API 29 it would widen
  into a foreground request. From API 30 the "dialog" is the app's location page in system settings.
  Below API 29 there is no separate grant and the entry is `Location`.
- **`AudioLibrary`** — `READ_MEDIA_AUDIO` from API 33, `READ_EXTERNAL_STORAGE` below.
- **`PhotoLibrary`** — `READ_EXTERNAL_STORAGE` up to API 32; `READ_MEDIA_IMAGES` + `READ_MEDIA_VIDEO`
  on API 33; on API 34+ also `READ_MEDIA_VISUAL_USER_SELECTED`, which makes the dialog offer "Select
  photos and videos". Every declared full-access string granted is `Granted`; the user-selected string
  alone is `Limited`, and a request from there shows the dialog again so the user can change the
  selection. An app that does not declare the user-selected string on API 34 gets Android's
  compatibility behaviour — a temporary full grant of the selected items — which reads `Granted`.
- **`PhotoLibraryAdd`** — `WRITE_EXTERNAL_STORAGE` up to API 28; from API 29 an app adds media
  through `MediaStore` with no permission, and the entry is `Granted`.
- **`Contacts`** — `READ_CONTACTS`, and `WRITE_CONTACTS` when declared, in one dialog; granted only
  when every declared one is.
- **`Calendar`** — `READ_CALENDAR` and `WRITE_CALENDAR` in one dialog. **`CalendarWriteOnly`** —
  `WRITE_CALENDAR`. Writing granted alone is `CalendarWriteOnly` `Granted` and `Calendar` not.
- **`MotionActivity`** — `ACTIVITY_RECOGNITION` from API 29; an install-time permission below, and
  `Granted`.
- **`BluetoothConnect`**, **`BluetoothAdvertise`** — their runtime permissions from API 31; no runtime
  grant below, and `Granted`.
- **`BluetoothScan`** — two different things on either side of API 31:
  - **API 31 and up:** `BLUETOOTH_SCAN`, declared with `neverForLocation`. Without that flag Android
    delivers scan results only to an app that *also* holds fine location and has location services
    on — a second permission group this entry will not fold into one answer. So the controller reads
    the flag from the app's own `PackageInfo`, once, and without it reports `Unavailable`, launches
    nothing, records nothing, and logs one warning naming the attribute.
  - **Below API 31:** scan results reach only an app holding location, so the entry is `Location`
    there in every respect.
  - **Not a permission, so not in the status:** Bluetooth switched on, and — below API 31 — location
    services switched on. [`availability`](#availability) reports both.

### Android-only permissions

- **`NearbyWifiDevices`** — `NEARBY_WIFI_DEVICES` from API 33; below it Wi-Fi scan results need
  location, and the entry is `Location`.
- **`LocalNetwork`** — `ACCESS_LOCAL_NETWORK`, a runtime permission (in the Nearby devices group) only
  on API 37+ for an app whose `targetSdkVersion` is 37+; `Granted` otherwise, read from the app's own
  `ApplicationInfo`.
- **`BodySensors`** — `BODY_SENSORS` up to API 35; from API 36 Android replaced it with Health
  Connect's `READ_HEART_RATE`, which also needs your app to declare a privacy-policy activity for
  Health Connect. **`BodySensorsBackground`** — `BODY_SENSORS_BACKGROUND` on API 33–35,
  `READ_HEALTH_DATA_IN_BACKGROUND` from 36, `BodySensors` below 33; requested only on top of
  `BodySensors`, and never in a shared dialog with it.
- **`Runtime(name)`** — by `PermissionInfo.protection` on the device: dangerous gets a dialog and the
  full bookkeeping keyed by `name`; any other level is `Granted` when held and `Unavailable`
  otherwise — a development permission granted with `adb shell pm grant` reads `Granted`; a name the
  package manager does not know is `Unavailable`.

### Roles and device admins

- **`Role(name)`** — `RoleManager` from API 29: `isRoleAvailable`, `isRoleHeld`, and
  `createRequestRoleIntent` started through the host's `launchForResult`. Whatever the result code,
  the role is re-read; not held afterwards is a refusal. Android stops showing a role's dialog after
  the user refuses it twice, which is when the entry reads `PermanentlyDenied`. `openSettings` opens
  `ACTION_MANAGE_DEFAULT_APPS_SETTINGS`, then the app's details page. Android shows the dialog only to
  an app that qualifies for the role; otherwise it refuses at once, and that counts as a refusal.
- **`DeviceAdmin(component)`** — `DevicePolicyManager.isAdminActive(component)`, requested through
  `ACTION_ADD_DEVICE_ADMIN` with `EXTRA_DEVICE_ADMIN` and re-read afterwards. A device owner or a
  profile owner set up over ADB (`dpm set-device-owner`) is an active admin and reads `Granted`.
  `openSettings` opens `ACTION_SECURITY_SETTINGS`.

### Watching for changes

`observe(permission)` re-reads the status on every activity resume — which is where a change made in
system settings, or the system auto-resetting an unused app's permissions, becomes visible — and after
every request through the same controller. It emits only when the status actually changed, and
unregisters from the `ActivityAccess` when collection stops.

### The settings trip

`openSettings(permission)` hands a `SystemScreenLauncher` from `kmptoolkit-activity` one request
with kind `PermissionScreen(permission)` and its candidates, most specific first:

| Permission | Candidates |
|---|---|
| `Notifications` | `ACTION_APP_NOTIFICATION_SETTINGS` with `EXTRA_APP_PACKAGE` (API 26+), then the app's details page |
| a special access | the table below |
| a role | `ACTION_MANAGE_DEFAULT_APPS_SETTINGS`, then the app's details page |
| a device admin | `ACTION_SECURITY_SETTINGS` |
| any other runtime entry | `ACTION_APPLICATION_DETAILS_SETTINGS` for this app |

The default launcher, `SystemScreenLauncher.callerTask(activityAccess)`, starts the first candidate the
device can show from the resumed activity, with no task flags, when called on the main thread: the
screen lands on your task and Back returns to your app. Off the main thread, with no activity resumed,
or from a `singleInstance` activity, it opens from the application context with
`FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_NEW_DOCUMENT`, in a task of its own:

- **Its own task, never a stale one.** `FLAG_ACTIVITY_NEW_DOCUMENT` reuses a task only when one is
  rooted at the same component with the same data: opening the same page again brings its existing
  task forward. Each different screen gets its own Recents card.
- **Two-pane Settings.** On large screens (AOSP 12L+) a Settings page started in a task of its own
  hands itself to the Settings homepage, whose task may be a stale one. Only a launch from your
  activity avoids it.
- **Lock-task (kiosk).** A page in a separate task needs the Settings package on your lock-task
  allowlist. A kiosk app passes `SystemScreenLauncher.SeparateTask` (or a launcher around it) — see
  [the guide](03-guide.md#a-kiosk-lock-task-app).
- **`true` is not "the user saw it".** Android has blocked activity starts from the background
  silently since API 29, and a start refused by lock-task mode also reports success.

The details are in
[`kmptoolkit-activity` — System screens and tasks](../kmptoolkit-activity/05-platform-notes.md#system-screens-and-tasks).

### Service screens

`openServiceSettings(service)` hands the launcher one request with kind
`ServiceSettingsScreen(service)`: for `Location`, `ACTION_LOCATION_SOURCE_SETTINGS`; for `Bluetooth`,
`BluetoothAdapter.ACTION_REQUEST_ENABLE` (the in-place prompt) and then `ACTION_BLUETOOTH_SETTINGS`. The
prompt needs `BLUETOOTH_CONNECT` from API 31; without it the settings screen is opened. For `Nfc`,
`Settings.Panel.ACTION_NFC` (API 29+) and then `ACTION_NFC_SETTINGS`.

### Answers arrive before the resume

Android delivers the answer of a permission dialog, a role screen or a device-admin screen to the
paused activity and resumes it right after, in the same main-thread message. A caller on
`Dispatchers.Main.immediate` (`viewModelScope`, `lifecycleScope`) that goes on to the next request
therefore continues *before* the resume, when no activity is resumed yet: a dialog launched there
finds none, and a Settings screen opened there takes the resume that follows the answer for the
user coming back. So the controller waits, before it puts any system UI on screen - a dialog, a role or
device-admin screen, a Settings screen - until an activity of the app is resumed: at once when one
is, at most one second otherwise. In a backgrounded app, where no activity ever resumes, the wait times
out once per call (later launches of the same call do not wait again) and the launch then goes on as it
always did: the host reports it could not be shown and the status is unchanged. The wait is separate
from the one after a refusal, which is for reading the rationale.

### The dialog host

The default `ActivityResultPermissionRequestHost` registers with the resumed `ComponentActivity`'s
`ActivityResultRegistry` under a key of its own, and registers again under the same key on every
activity that resumes while a request is pending. The registry keeps a launched request's key across
a configuration change and delivers the answer when something registers for it there, so a dialog
answered while the activity was being recreated still reaches the waiting request. Process death
ends the request: nothing in the new process is waiting, and nothing was recorded. The key carries a
random token of the running process, so the answer to a dialog that was up when the process died,
which the restored activity's registry parks under the old key, never matches a request of the new
process and is never taken for its first one. The dead request's answer stays unread in that
activity's saved state until the activity finishes (one small entry; no public registry API can
remove it). The same holds for the key of a dialog that was still up when the process died; the key of an
answered one is released.

The host holds the activity whose registry the dialog uses only while that dialog is showing; nothing
is kept between requests. An activity destroyed for recreation (a configuration change, the system
reclaiming it) is let go at its destroy, and the answer is picked up from the recreated instance when
it resumes. An activity that another live one covered while the dialog was up stays registered until
the request ends, since the answer goes to the registry the dialog was started from; every
registration, including one the registry handed a waiting answer to during registration, is dropped
when the request ends. A registration dropped from inside the registry's own result callback is unregistered
at once and again from a post to the main looper, which runs after the registry's dispatch and frees the
request code (the registry keeps the code of an unregistered key until the dispatch is over, and it would
otherwise stay for every answered dialog, in memory and in the activity's saved state); the post leaves the
key alone when a newer request of the host has taken it on that activity meanwhile. A request ends when the user answers, when the activity the dialog was shown
from (or its recreated instance) is finished (destroyed, or another activity resumes over it), or at
process death. Only that activity decides it: another activity of the app that opens and finishes
while the dialog is up (a trampoline or deep-link screen) never ends the request, and the activity the
dialog came from finishing behind another live one does. An origin the system destroyed for
recreation and that is never recreated leaves the request pending until the answer arrives; with a
dialog up the only recreation that happens is a configuration change, which recreates it at once. A caller that is cancelled
while the dialog is up does **not** withdraw it: the system dialog cannot be taken back, so the
request stays pending until the user answers, the answer is then discarded, and a launch in that
window returns `false` like any launch while one is pending.

The controller covers that window for the request queued behind the cancelled one: it waits until the
host is free (the stale dialog answered or abandoned) and then launches its own dialog. The wait is
bounded at 30 seconds (an internal constant, not configurable) and ends at once if the waiting caller
is cancelled. When the stale dialog is still up at the bound, the waiting request fails like a refused
launch: nothing is shown and the current status is returned. A request arriving after the wait has
timed out is not held again: it fails at once the same way, without a call to the host, for as long as
that dialog is up (once the host reports it done, the next request launches its own), so a host never
sees a launch while a dialog is pending.

Every `createPermissionController` call without an `activityAccess` shares one activity tracker per
`Application`, a lifecycle callback registered on first use that lives as long as the process and is
never released, so a controller per screen adds no callbacks. Pass one shared `ActivityAccess` if
another factory of yours should track the same activities.

### `minSdk`

24, matching the rest of the toolkit.

## Special accesses

None of these need a manifest declaration to be *checked*. Actually being granted one still requires
your manifest to declare its permission where it has one — `SCHEDULE_EXACT_ALARM`,
`SYSTEM_ALERT_WINDOW`, `WRITE_SETTINGS`, `MANAGE_EXTERNAL_STORAGE`, `PACKAGE_USAGE_STATS`,
`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `ACCESS_NOTIFICATION_POLICY`, `MANAGE_MEDIA`,
`REQUEST_INSTALL_PACKAGES`, `USE_FULL_SCREEN_INTENT` — and this module never declares one for you.

| `AndroidPermission` | Android API | Settings screens, in the order tried |
|---|---|---|
| `ExactAlarm` | `AlarmManager.canScheduleExactAlarms()` (API 31+; `Granted` below) | `ACTION_REQUEST_SCHEDULE_EXACT_ALARM` with `package:`, then without |
| `Overlay` | `Settings.canDrawOverlays()` | `ACTION_MANAGE_OVERLAY_PERMISSION` with `package:`, then without |
| `WriteSettings` | `Settings.System.canWrite()` | `ACTION_MANAGE_WRITE_SETTINGS` with `package:`, then without |
| `AllFilesAccess` | `Environment.isExternalStorageManager()` (API 30+; `Granted` below) | `ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` with `package:`, then `ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION` |
| `UsageStatsAccess` | `AppOpsManager` (`OPSTR_GET_USAGE_STATS`) | `ACTION_USAGE_ACCESS_SETTINGS` (with `EXTRA_APP_PACKAGE` from API 29) |
| `IgnoreBatteryOptimizations` | `PowerManager.isIgnoringBatteryOptimizations()` | `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` with `package:` (a dialog), then `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` |
| `NotificationListenerAccess` | `NotificationManagerCompat.getEnabledListenerPackages()` | `ACTION_NOTIFICATION_LISTENER_SETTINGS` |
| `DoNotDisturbAccess` | `NotificationManager.isNotificationPolicyAccessGranted` | `ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS` |
| `MediaManagement` | `MediaStore.canManageMedia()` (API 31+; `Unavailable` below) | `ACTION_REQUEST_MANAGE_MEDIA` with `package:` |
| `InstallPackages` | `PackageManager.canRequestPackageInstalls()` (API 26+; `Unavailable` below) | `ACTION_MANAGE_UNKNOWN_APP_SOURCES` with `package:`, then without |
| `FullScreenNotifications` | `NotificationManager.canUseFullScreenIntent()` (API 34+); below it `Granted` when `USE_FULL_SCREEN_INTENT` is declared, `Unavailable` when not | `ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT` with `package:` |
| `KeepPermissionsWhenUnused` | `PackageManager.isAutoRevokeWhitelisted` (API 30+; `Granted` below) | `Intent.ACTION_AUTO_REVOKE_PERMISSIONS` with `package:` |
| `AccessibilityService(component)` | `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`; `Unavailable` for an unknown service | `ACTION_ACCESSIBILITY_SETTINGS` |

`request` of a special access returns at the first resume of an activity of the app after the Settings
screen opened. With several windows of the app on screen (split screen, freeform, activity embedding), a
window beside Settings that is recreated (fold, rotation, theme or density change) counts, and the
request then returns the status unchanged while Settings is still open; `observe` and
`PermissionRequestFlow.refresh` pick up the user's choice at the next resume. A precise "the window
Settings covered resumed" rule needs a pause signal the activity tracker does not have, and every guess
without one can hang a request, which holds the controller's request lock; an early return is harmless.

A platform call that throws — `isExternalStorageManager` is known to on some OEM builds — reads as not
granted, and is logged.

The runtime path has the same guard, with a fallback for each read that is the answer the platform
cannot contradict, logged once per read and Android string: the notification switch below API 33
(`areNotificationsEnabled`) reads as off, i.e. `PermanentlyDenied`; the device-policy lookup reads as
"not restricted"; the rationale lookup reads as "cannot tell" (`NotDetermined`, or
`Denied(explainFirst = false)` once the dialog was shown); the protection-level lookup reads as "the
device does not know it" (`Unavailable` for a `Runtime(name)`). `checkSelfPermission` is not guarded: it
fails only when the system server is dead, and no honest fallback exists.

**Why the fallbacks.** Some OEM Settings apps drop a package-specific screen while keeping the list
it belongs to. Each entry that has both tries this app's own page first and then the generic list of
the same access, one tap away from the toggle. Only public platform actions are used, at the API
levels that define them; usage access, notification listeners, Do Not Disturb and accessibility have
one candidate because their action already is the list. `ExactAlarm` and `MediaManagement` below API
31, `AllFilesAccess` and `KeepPermissionsWhenUnused` below API 30, `InstallPackages` below API 26 and
`FullScreenNotifications` below API 34 have nothing to open: a request returns the status at once
without calling the launcher, and `openSettings` returns `false`.

`NotificationListenerAccess` additionally needs a manifest-declared listener `<service>` of your own,
bound with `BIND_NOTIFICATION_LISTENER_SERVICE` — this module only reports and redirects to the
toggle. `KeepPermissionsWhenUnused` needs no declaration; its switch is the one labelled "Pause app
activity if unused" or "Remove permissions if app is unused", and the access is granted while it is
off.

## iOS

### The one rule that shapes the API

**iOS shows its permission prompt at most once per install.** A refusal is final; only system
settings can change it. So the iOS controller never returns `Denied` for a refusal — it is
`PermanentlyDenied` immediately — with a single exception: `LocationBackground` while location is
"when in use", which iOS may still upgrade once (`Denied(explainFirst = true)`).

The practical consequence for your UI: if a permission needs explaining, explain it *before*
calling `request()`, while the status is still `NotDetermined` (`beforeFirstRequest` of a flow's
policy). See [`03-guide.md`](03-guide.md#explain-before-asking-on-ios).

### App Review and screens before a prompt

Apple's App Review guidelines (5.1.1) restrict what a screen in front of a permission prompt may do. A
screen the user can decline without ever reaching the system prompt is your app's risk to judge; the
library only reports the moment and shows nothing itself.

The deployment target is iOS 15. APIs introduced later — the iOS 17 EventKit access levels, the
iOS 18 limited contacts status — are reached behind a runtime OS check.

### What each entry maps to

| Entry | API | Fit |
|---|---|---|
| `Camera` | `AVCaptureDevice.authorizationStatus(for: .video)` + `requestAccess` | **Clean.** Restricted is `Restricted`. |
| `Microphone` | `AVAudioSession.recordPermission` + `requestRecordPermission` | **Clean.** No restricted state exists. |
| `Notifications` | `UNUserNotificationCenter.getNotificationSettings` + `requestAuthorization` with `IosPermissionOptions.notificationOptions` | **Asynchronous.** Provisional is `Limited`, and a request from it asks again without `Provisional`, which shows the full prompt; ephemeral (an App Clip) is `Granted`. `openSettings` opens the app's notification page on iOS 15.4+ (`UIApplicationOpenNotificationSettingsURLString`), the app's page below. |
| `Location` | `CLLocationManager.authorizationStatus` + `requestWhenInUseAuthorization` | **Folded.** "When in use" and "always" are granted; reduced accuracy is `Limited`. The answer arrives through the delegate, which `request` awaits — with the same fallback as `LocationBackground`: if iOS shows no prompt (Location Services off device-wide) or the user leaves it unanswered, `request` returns the status as it is instead of waiting for ever. **Upgrade from `Limited`:** iOS shows no authorization prompt again, so a request returns `Limited` at once — unless `IosPermissionOptions.temporaryFullAccuracyPurposeKey` is set, when it asks for temporary full accuracy (`requestTemporaryFullAccuracyAuthorization(withPurposeKey:)`, iOS 14+) and returns `Granted` while full accuracy lasts or `Limited` if the user declined. Android shows the precise-location dialog again with no setting. |
| `LocationBackground` | the same manager + `requestAlwaysAuthorization` | **Folded, with one inference.** Only "always" is granted (`Limited` with reduced accuracy); "when in use" is `Denied(explainFirst = true)`. iOS shows the upgrade prompt **at most once** and says nothing when it declines, so `request` waits for a changed status or — if the app did not resign active within a second — returns the status as it is. Once the upgrade was asked for in this process and the status stayed "when in use", the entry reads `PermanentlyDenied`. While location is not determined, a request asks for "when in use" first. |
| `AudioLibrary` | `MPMediaLibrary.authorizationStatus` + `requestAuthorization` | **Clean.** The user's music library. |
| `PhotoLibrary` | `PHPhotoLibrary.authorizationStatus(for: .readWrite)` + `requestAuthorization(for:)` | **Clean.** `.limited` is `Limited`; iOS does not prompt again from there — `presentLimitedPhotoLibraryPicker` lets the user change the selection. |
| `PhotoLibraryAdd` | the same, for `.addOnly` | **Clean.** |
| `Contacts` | `CNContactStore.authorizationStatus(for: .contacts)` + `requestAccess` | **Clean.** `.limited` (iOS 18+) is `Limited`. |
| `Calendar` | `EKEventStore.authorizationStatus(for: .event)` + `requestFullAccessToEvents` (iOS 17+) or `requestAccess(to: .event)` | **Folded.** Write-only access is `Limited`; a request from it asks for full access. |
| `CalendarWriteOnly` | the same status + `requestWriteOnlyAccessToEvents` (iOS 17+) or `requestAccess(to: .event)` | **Folded.** Write-only or full access is `Granted`. Below iOS 17 there is no write-only access: the request asks for, and grants, full access. |
| `MotionActivity` | `CMMotionActivityManager.authorizationStatus()`; the request is an empty activity query, which raises the prompt | **Clean, indirectly requested.** No motion hardware (`isActivityAvailable() == false`, every simulator) is `availability` `HardwareAbsent`, and a request shows nothing. |
| `BluetoothConnect`, `BluetoothScan`, `BluetoothAdvertise` | `CBManager.authorization` + a `CBCentralManager` created to raise the prompt | **One authorization.** iOS has no "request Bluetooth permission" call: the prompt appears when the app first creates a manager, which `request` does with the power alert turned off. All three entries report the same status, and a request for one answers all three. |
| `NotificationChannel(id)` | as `Notifications` | **Same as `Notifications`.** iOS has no per-category switch. |
| `Nfc` | none; `availability` reads `NFCReaderSession.readingAvailable` | **No authorization.** `Granted` with the purpose string, `Unavailable` without; a request shows nothing. |
| `Tracking` | `ATTrackingManager.trackingAuthorizationStatus` + `requestTrackingAuthorization` | **Clean.** Shown only while the app is active; with "Allow Apps to Request to Track" off, a refusal without a prompt. |
| `SpeechRecognition` | `SFSpeechRecognizer.authorizationStatus()` + `requestAuthorization` | **Clean.** |
| `Reminders` | `EKEventStore.authorizationStatus(for: .reminder)` + `requestFullAccessToReminders` (iOS 17+) or `requestAccess(to: .reminder)` | **Clean.** |
| `FocusStatus` | `INFocusStatusCenter.default.authorizationStatus` + `requestAuthorization` | **Clean.** |
| `Alarms` | the app's `IosAlarmAuthorization` over `AlarmManager.authorizationState` + `requestAuthorization()` | **Supplied by the app.** AlarmKit is Swift-only. iOS 26+; `Unavailable` below. |

`openSettings` on iOS opens `UIApplicationOpenSettingsURLString` (or the notification page) on the
main queue, so `true` means "handed to UIKit" rather than "the settings screen is up". There is no
per-permission page.

## What is not in the vocabulary

- **HealthKit** authorizes per data type and deliberately hides whether read access was granted, so
  there is no single status to report honestly. It belongs in a module of its own.
- **iOS local network privacy** (`NSLocalNetworkUsageDescription`) has no status API — the prompt
  appears on the first local network traffic and the app is never told the answer. Android's
  `LocalNetwork` is modelled; iOS's is not.
- **A notification listener by component**, the default input method and HomeKit, NFC and Nearby
  Interaction are not modelled. `NotificationListenerAccess` covers "is any of this app's listeners
  enabled"; roles other than `Role.Home` are reached by name.
- **Exact alarms on iOS** — nothing to grant. Shared code that needs `AndroidPermission.ExactAlarm`
  takes it as a value; see [the guide](03-guide.md#platform-permissions-from-shared-code).

## Read next

- [`06-testing.md`](06-testing.md) — the fixture, and what to assert
- [`04-api-reference.md`](04-api-reference.md) — every public symbol
