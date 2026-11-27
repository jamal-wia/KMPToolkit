# kmptoolkit-flashlight — Platform notes

What differs behind `Flashlight`, and the one thing that is refreshingly simple compared to most
hardware-backed modules in this suite: there is nothing to declare.

## Permissions

### Android — none

Torch mode is reached through `CameraManager.setTorchMode(cameraId, enable)`, which needs **no
permission at all** — not even `android.permission.CAMERA`. That permission gates opening a
capture session (`CameraDevice`, previews, photos, video); this module never opens one. There is
nothing to add to your manifest, and nothing this library declares in its own.

### iOS — none

`AVCaptureDevice`'s torch is reached without a capture session either. iOS gates camera access
(`NSCameraUsageDescription`, the `AVCaptureDevice.authorizationStatus` prompt) behind *starting a
capture session* — again, something this module never does. No `Info.plist` entry, no user
consent dialog.

**Practical consequence:** unlike `kmptoolkit-haptics` (`VIBRATE`) or the permissions
`kmptoolkit-permission` asks for, there is no missing-declaration failure mode to document here, because there is no
declaration to forget.

## Android

### Finding the torch

```kotlin
manager.cameraIdList.firstOrNull { cameraId ->
    manager.getCameraCharacteristics(cameraId)
        .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
}
```

The first camera reporting a flash unit wins — usually the back camera, but the module does not
assume a lens position, only the characteristic. Resolution happens once, at construction:
`isAvailable` is `torchCameraId != null` for the rest of the instance's lifetime.

**A rear camera with no flash unit is the common case this module is built to degrade
gracefully on**, not an edge case: plenty of tablets have a camera and no flash.

### The blink loop

```kotlin
while (isActive) {
    setTorch(cameraId, on = true)
    delay(pattern.on)
    setTorch(cameraId, on = false)
    delay(pattern.off)
}
```

Runs on `Dispatchers.Default` inside a `SupervisorJob`-scoped coroutine started by `start`. The
loop's `finally` block turns the torch off unconditionally, so cancellation landing mid-cycle — a
`stop()` call, or a second `start()` replacing the pattern — can never leave the torch lit.

### Failure handling

`CameraManager.setTorchMode` can throw:

| Exception | Cause | Handling |
|---|---|---|
| `CameraAccessException` | Another app holds the camera, or the system refuses the request | Swallowed at the call site; that blink cycle is silently skipped |
| `IllegalArgumentException` | The camera id stopped being valid (a hot-unplugged external camera) | Swallowed the same way |
| `SecurityException` | The app may not use the camera right now (background use, device policy, camera privacy settings): the platform's mapping of the camera service's permission-denied error | Swallowed the same way |

The platform list above is not closed. The shared blink loop (`TorchBlinker`, used by both platforms)
wraps **every** torch switch and swallows any `Exception` it raises (an `Error` is not caught), on
every call, not just the first. A refused switch is a lost cue: the loop keeps asking each cycle, so
a camera regained mid-blink resumes flashing on its own, and `stop()` always reaches the point where
it cancels a running loop.

Creation is covered the same way: a camera that vanished between `cameraIdList` and
`getCameraCharacteristics`, or that the system refuses to describe, is skipped and the search goes
on to the next camera; a camera service that cannot list its cameras at all gives `isAvailable ==
false`. Neither makes `createFlashlight` throw.

## iOS

### Finding the torch

```kotlin
AVCaptureDeviceDiscoverySession.discoverySessionWithDeviceTypes(
    deviceTypes = listOf(AVCaptureDeviceTypeBuiltInWideAngleCamera),
    mediaType = AVMediaTypeVideo,
    position = AVCaptureDevicePositionBack,
).devices.filterIsInstance<AVCaptureDevice>().firstOrNull { it.hasTorch }
```

Unlike the Android implementation, this lookup runs on every `start` and `stop` rather than being
cached at construction — `AVCaptureDevice` instances are not meant to be held across configuration
changes, and re-discovering is cheap. The practical behavior is identical: `isAvailable` reflects
whatever the device reports right now, and a device without a back wide-angle camera with a torch
(the iOS Simulator, always) reports `false`.

### The blink loop

Not just structurally identical to Android's — the same code. Both platforms hand their torch switch
to one shared loop: a `SupervisorJob`-scoped coroutine on `Dispatchers.Default`, a `finally` that
turns the torch off unconditionally, replaced rather than stacked on a second `start`. The running
job is swapped atomically, and every job — a new loop, or a stop's switch-off — first waits for the
one it replaced to finish, without that wait being cut short if it is itself replaced. That is what
makes concurrent calls safe and keeps a new pattern's first flash whole after either a replacement or
a `stop`.

### `lockForConfiguration`

AVFoundation requires exclusive configuration access around a torch change:

```kotlin
if (!device.isTorchModeSupported(mode)) return
if (!device.lockForConfiguration(null)) return
device.setTorchMode(mode)
device.unlockForConfiguration()
```

A failed lock means something else is configuring the device at that instant — the cycle is
skipped silently, exactly like a swallowed `CameraAccessException` on Android, and the next cycle
tries again.

## Behavior identical on both platforms

No permission, no capture session, no manifest or `Info.plist` entry. Both implementations run the
same blink loop: they replace rather than stack a second `start` — also when the calls race from
different threads or from different instances, which share one process-wide loop — and guarantee the torch is off once `stop` runs or the blink job is cancelled. Neither platform reports back whether the LED
physically lit — `isAvailable` is the only synchronous fact either one can offer.
