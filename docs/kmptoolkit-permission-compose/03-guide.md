# kmptoolkit-permission-compose — Guide

The flow itself, its states and its policy, are covered in
[`kmptoolkit-permission`'s guide](../kmptoolkit-permission/03-guide.md).

## The remembered flow

- The state is kept with the composition (`rememberSaveable`), so it survives an Android activity
  recreation and process death: it is restored and then checked against the system with `refresh()`.
  An explanation on screen is restored; a pending settings trip is resolved on return.
- With `refreshOnResume` (the default), `refresh()` runs on every resume, and at once when the
  composition is already resumed. A permission already held therefore makes a new flow `Granted` without
  `start()`. A restored flow is refreshed even with `refreshOnResume = false`: on each resume while it is at `Idle`, so that
  the answer to a dialog that was up during a recreation is picked up.
- A change of `permission` gives a new flow at `Idle`. A change of `controller`, `policy` or
  `requiresFullAccess` gives a new flow that carries the previous state on, so **pass the same
  controller instance on every recomposition** (remember it, or take it from your dependency graph).
- While the current flow is `Requesting` it stays the one returned, and the new one is built from what
  the answer made of it. A `start()` or `explanationAccepted()` that has not reached the system UI when the new flow is built
  finishes on the previous one.
- A request started by `start()` belongs to the coroutine that called it. Launch it in a scope that lives
  as long as the composition, such as `rememberCoroutineScope()`. If the composition goes away with the
  dialog up, the answer is not mapped and the next resume reads the grant.

## Per screen, per purpose

```kotlin
val flow = rememberPermissionRequestFlow(
    permission = CommonPermission.Location,
    controller = controller,
    policy = ExplanationPolicy(serviceDisabled = AvailabilityHandling.Explain, partialGrant = true),
    requiresFullAccess = true,
)
```

The screen that builds the flow knows why it asks, so it words each moment for that purpose.

## A flow owned by a ViewModel

A flow that must outlive the composition belongs in a `ViewModel`, with
[its state saved by you](../kmptoolkit-permission/03-guide.md#saving-the-state). Pass the owner's scope to
the host: its default is cancelled when an activity is recreated, which would abandon the request. If a
controller of your own can throw from `request`, the exception goes to that scope's `CoroutineExceptionHandler`.

```kotlin
PermissionExplanationHost(viewModel.microphone, scope = viewModel.viewModelScope) { request ->
    MicrophoneExplanation(request.moment, request.next, onAccept = request::accept, onDecline = request::decline)
}
```

Also call `refresh()` when the screen resumes, for example with `LifecycleResumeEffect`; only
`rememberPermissionRequestFlow` does it for you.

## The explanation request

`PermissionExplanationHost` calls its content only while the flow is in `AwaitingExplanation`, with a
`PermissionExplanationRequest`: the `permission`, the `moment`, `next` (to label the button), `accept()`
and `decline()`. The first answer counts: a double tap, a dismiss after a confirm, or an answer to a
question the flow has left, do nothing. Where `next` is `ExplanationNext.None`, show a single
acknowledging button.

**One saved flow per channel.** The saved state is keyed by `permission.id`, so flows for two
`CommonPermission.NotificationChannel` values never restore into each other.
