# kmptoolkit-permission-compose — Overview

Compose Multiplatform wiring for [`kmptoolkit-permission`](../kmptoolkit-permission/01-overview.md), on
Android and iOS:

- `rememberPermissionRequestFlow` — a `PermissionRequestFlow` scoped to the composition, saved across
  recreation and process death and refreshed on every resume;
- `PermissionExplanationHost` — calls your UI while the flow waits for an explanation, and drives the
  flow with its answer.

```kotlin
val flow = rememberPermissionRequestFlow(CommonPermission.Camera, controller)
val scope = rememberCoroutineScope()

PermissionExplanationHost(flow) { request ->
    AlertDialog(
        onDismissRequest = request::decline,
        confirmButton = { TextButton(onClick = request::accept) { Text(continueLabel(request.next)) } },
        dismissButton = { TextButton(onClick = request::decline) { Text("Not now") } },
        text = { Text(cameraExplanation(request.moment)) },
    )
}

Button(onClick = { scope.launch { flow.start() } }) { Text("Scan") }
```

## What it is not

- **No UI and no text.** The dialog, sheet or screen and every word on it are yours.
- **No controller.** Build it in platform code, as in
  [`kmptoolkit-permission`'s getting started](../kmptoolkit-permission/02-getting-started.md), and pass it in.
- **No desktop target**, because `kmptoolkit-permission` has none.

It is a separate artifact so that `kmptoolkit-permission` stays free of any UI framework.

## Read next

- [`02-getting-started.md`](02-getting-started.md)
- [`03-guide.md`](03-guide.md)
- [`04-api-reference.md`](04-api-reference.md)
- [`05-platform-notes.md`](05-platform-notes.md)
