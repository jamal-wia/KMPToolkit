# kmptoolkit-permission-compose — Platform notes

Manifest and `Info.plist` requirements are those of
[`kmptoolkit-permission`](../kmptoolkit-permission/05-platform-notes.md); this module adds none.

## Android

- The state survives a configuration change and process death through the activity's saved state.
- A process killed with a special-access screen up restores as a pending settings trip and is resolved on
  the next resume. Process death with a permission dialog up is not supported, as in the base module; the
  flow restores at `Idle`.
- A configuration change with a permission dialog up cancels a `start()` launched in the composition;
  the flow returns to `Idle` and the next resume reads the answer. A `ViewModel`-owned flow keeps going.

## iOS

- Compose Multiplatform does not restore saved state after a relaunch, so a flow starts at `Idle` again.
  iOS terminates an app when the user changes one of its privacy permissions in Settings, and the next
  `start()` or `refresh()` reads the new grant.
- Returning from Settings without a change resumes the lifecycle, which refreshes the flow. On Android
  that refresh may make one request first, for a permission that reads permanently denied ("Ask every
  time" reads the same); the other platforms ask nothing.
