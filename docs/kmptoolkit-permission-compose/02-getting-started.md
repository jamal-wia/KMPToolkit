# kmptoolkit-permission-compose — Getting started

## 1. Add the dependency

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.platform("io.github.jamal-wia:kmptoolkit-bom:<version>"))
            implementation("io.github.jamal-wia:kmptoolkit-permission-compose")
        }
    }
}
```

`kmptoolkit-permission` comes transitively. Declare each permission in your own manifest and
`Info.plist`, as described in
[its platform notes](../kmptoolkit-permission/05-platform-notes.md).

## 2. Ask for a permission

Create the controller once in platform code and pass the same instance to your composables.

```kotlin
@Composable
fun ScanScreen(controller: PermissionController) {
    val flow = rememberPermissionRequestFlow(CommonPermission.Camera, controller)
    val state by flow.state.collectAsState()
    val scope = rememberCoroutineScope()

    PermissionExplanationHost(flow) { request ->
        AlertDialog(
            onDismissRequest = request::decline,
            confirmButton = { TextButton(onClick = request::accept) { Text(continueLabel(request.next)) } },
            dismissButton = { TextButton(onClick = request::decline) { Text("Not now") } },
            text = { Text(cameraExplanation(request.moment)) },
        )
    }

    when (state) {
        PermissionFlowState.Granted, PermissionFlowState.Limited -> CameraPreview()
        else -> Button(onClick = { scope.launch { flow.start() } }) { Text("Scan") }
    }
}
```

`continueLabel`, `cameraExplanation` and `CameraPreview` are yours.

## What you did not have to write

- A `refresh()` on every resume, including the return from a system screen.
- Saving and restoring the state.
- Guarding your buttons against a double tap, or a dismiss that follows a confirm.
