# kmptoolkit-permission — Migrating to 8.0

8.0 reshapes `PermissionRequestFlow` so that every moment a screen has to handle can stop it and every
ending says why. `PermissionController`'s existing members, `PermissionStatus` and the stored flags are
unchanged.

## Names

| 7.x | 8.0 |
|---|---|
| `PermissionFlowState.AwaitingRationale` | `AwaitingExplanation(AfterRefusal, SystemDialog)`; for a special access, role or device admin that shows a screen, `AwaitingExplanation(BeforeSettingsScreen, SystemScreen)` |
| `PermissionFlowState.AwaitingSettings` | `AwaitingExplanation(SettingsOnly, AppSettings)` |
| `PermissionFlowState.Denied` | `NotGranted(reason)`: `RefusedInSystemUi` or `Declined(moment)` |
| `PermissionFlowState.Unavailable` | `NotGranted(Unavailable)` or `NotGranted(Restricted)` |
| `PermissionFlowState.Requesting` (object) | `Requesting(surface)` |
| `rationaleAcknowledged()` | `explanationAccepted()` |
| `rationaleDismissed()`, `settingsDeclined()` | `explanationDeclined()` |
| `flow.openSettings()` | `explanationAccepted()` on the settings moment (`controller.openSettings` remains for direct use) |

```kotlin
// 7.x
when (flow.start()) {
    PermissionFlowState.AwaitingRationale -> showRationale()
    PermissionFlowState.AwaitingSettings -> showSettingsPrompt()
    else -> Unit
}

// 8.0
when (val state = flow.start()) {
    is PermissionFlowState.AwaitingExplanation -> showExplanation(state.moment, state.next)
    is PermissionFlowState.Requesting -> Unit // a data class now: the branch needs `is`
    else -> Unit
}
```

## Behaviour changes

- **`refresh()` keeps `NotGranted`.** 7.x cleared a `Denied` and could raise the dialog the user had just
  declined again on resume. Call `start()` or `reset()` to try again; a grant made meanwhile is still
  picked up.
- **`refresh()` from `Idle` only picks up a usable grant.** It no longer raises an explanation or reports
  `Unavailable`, so a screen that called it on entry to show a settings banner or a rationale, or to hide a
  feature, now stays at `Idle`. Call `start()` (from a user action) to get the moment, or `controller.check()` to
  show a status.
- **A cancelled request on a system screen stays pending.** A request cancelled or failing while a system screen
  is up leaves the flow at `AwaitingReturnFromSettings(BeforeSettingsScreen)`, not `Idle`, until `refresh()` or
  `reset()`.
- **A settings trip is remembered.** Accepting a settings moment moves the flow to
  `AwaitingReturnFromSettings`, and `refresh()` resolves it.
- **`Restricted` is no longer merged into `Unavailable`.**
- **A device without the hardware ends at `NotGranted(HardwareAbsent)`** without asking (an Android
  device without a camera or microphone, an iOS Simulator for the camera).
  `ExplanationPolicy(hardwareAbsent = AvailabilityHandling.Ignore)` asks as before.
- **iOS motion without hardware** reads `availability` `HardwareAbsent` instead of status `Unavailable`.
- **iOS location with Location Services off** stops with the service moment, instead of asking or of the app
  settings page, whatever `serviceDisabled` says.
- **Android 11+ background location stops at `BeforeSettingsScreen`** by default, because asking leaves
  the app. So do the other requests that open a screen.
- **Switched-off services are ignored** unless the policy says otherwise, as before.
- **Android asks again from `PermanentlyDenied`.** `request` now asks the system for a runtime permission
  in that state, because "Ask every time" picked in settings reads the same. A permanent denial is
  answered with nothing on screen and the status stays. So request on a user's action only: a request made
  from a resume callback can repeat without end; on resume use `check`, `observe` or `flow.refresh()`.
- **A return from settings can show a dialog.** After a settings-only trip on Android, `refresh()` makes
  that one request before the flow reports "still missing". Do not cancel `refresh()` because the screen
  paused; see [`03-guide.md`](03-guide.md#returning-from-settings). With `settingsOnly = false`, `start()`
  makes that request instead.

## New cases

8.0 adds `CommonPermission.NotificationChannel` and `CommonPermission.Nfc`, `DeviceService.Nfc`,
`PermissionAvailability.NotificationChannelDisabled` and the moment and reason of the same name. An
exhaustive `when` without `else` over `CommonPermission`, `DeviceService`, `PermissionAvailability`,
`ExplanationMoment` or `NotGrantedReason` has to handle them.

8.0 also adds `IosPermission.Alarms` (handle it in an exhaustive `when` over `IosPermission`) and
`IosPermissionOptions.alarmAuthorization`: recompile code built against 7.x, and pass the new argument
(`nil` for none) from Swift code that calls the initializer.

## Custom controllers

`availability`, `requestSurface`, `mayPromptWhenPermanentlyDenied` and `openServiceSettings` have default bodies, so your own
`PermissionController` and decorators compile unchanged. A decorator around a real controller must forward
all four: one that uses `by delegate` does, one written member by member gets the defaults and the flow then
shows wrong moments.

## Android

A custom `SystemScreenLauncher` can now receive a `ServiceSettingsScreen(service)` kind: an exhaustive
`when` over your screen kinds needs an `else`.

## Tests

`FakePermissionController`: from `Limited`, a `scriptRequest` alone no longer changes anything. Add
`setRequestSurface(permission, RequestSurface.SystemDialog)`; see [`06-testing.md`](06-testing.md).
