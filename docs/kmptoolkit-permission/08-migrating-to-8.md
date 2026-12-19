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
    else -> Unit
}
```

## Behaviour changes

- **`refresh()` keeps `NotGranted`.** 7.x cleared a `Denied` and could raise the dialog the user had just
  declined again on resume. Call `start()` or `reset()` to try again; a grant made meanwhile is still
  picked up.
- **A settings trip is remembered.** Accepting a settings moment moves the flow to
  `AwaitingReturnFromSettings`, and `refresh()` resolves it.
- **`Restricted` is no longer merged into `Unavailable`.**
- **A device without the hardware ends at `NotGranted(HardwareAbsent)`** without asking (an Android
  device without a camera or microphone, an iOS Simulator for the camera).
  `ExplanationPolicy(hardwareAbsent = AvailabilityHandling.Ignore)` asks as before.
- **iOS motion without hardware** reads `availability` `HardwareAbsent` instead of status `Unavailable`.
- **iOS location with Location Services off** stops with the service moment instead of the app settings
  page, whatever `serviceDisabled` says.
- **Android 11+ background location stops at `BeforeSettingsScreen`** by default, because asking leaves
  the app. So do the other requests that open a screen.
- **Switched-off services are ignored** unless the policy says otherwise, as before.

## Custom controllers

`availability`, `requestSurface` and `openServiceSettings` have default bodies, so your own
`PermissionController` and decorators compile unchanged. A decorator that forwards with `by delegate`
forwards them too.

## Android

A custom `SystemScreenLauncher` can now receive a `ServiceSettingsScreen(service)` kind: an exhaustive
`when` over your screen kinds needs an `else`.

## Tests

`FakePermissionController`: from `Limited`, a `scriptRequest` alone no longer changes anything. Add
`setRequestSurface(permission, RequestSurface.SystemDialog)`; see [`06-testing.md`](06-testing.md).
