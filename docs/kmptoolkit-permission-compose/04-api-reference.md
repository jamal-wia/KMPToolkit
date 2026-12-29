# kmptoolkit-permission-compose — API reference

Package `io.github.jamal_wia.kmptoolkit.permission.compose`. Targets: Android, iOS.

## `rememberPermissionRequestFlow`

```kotlin
@Composable
public fun rememberPermissionRequestFlow(
    permission: Permission,
    controller: PermissionController,
    policy: ExplanationPolicy = ExplanationPolicy(),
    requiresFullAccess: Boolean = false,
    refreshOnResume: Boolean = true,
): PermissionRequestFlow
```

A flow scoped to the composition, saved with it and restored through `restore()` and `refresh()`. A
change of `permission` gives a new flow at `Idle`; a change of the other flow inputs gives one carrying
the previous state on, built after a running request has finished. `refreshOnResume` calls `refresh()`
on every lifecycle resume; without it a restored flow is still refreshed on resume while it is at `Idle`.
Such a `refresh()` is cancelled on pause, except while it is `Requesting`: after a settings trip on
Android it may show one dialog, which pauses the screen. See the [guide](03-guide.md#the-remembered-flow).

## `PermissionExplanationHost`

```kotlin
@Composable
public fun PermissionExplanationHost(
    flow: PermissionRequestFlow,
    scope: CoroutineScope = rememberCoroutineScope(),
    content: @Composable (PermissionExplanationRequest) -> Unit,
)
```

Calls `content` while `flow` is in `AwaitingExplanation`, and nothing otherwise. `scope` is where
`explanationAccepted()` runs, including the system request it makes.

## `PermissionExplanationRequest`

```kotlin
@Stable
public class PermissionExplanationRequest {
    public val permission: Permission
    public val moment: ExplanationMoment
    public val next: ExplanationNext
    public fun accept()
    public fun decline()
}
```

Constructed by the host only. The first answer counts; later ones, and answers to a state the flow has
left, are ignored. `accept()` launches `explanationAccepted()` in the host's scope; `decline()` calls
`explanationDeclined()`.

**Threading:** call from the main thread, as any composable and its callbacks do.
