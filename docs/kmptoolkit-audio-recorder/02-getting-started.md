# kmptoolkit-audio-recorder — Getting started

## 1. Add the dependency

```kotlin
// shared/build.gradle.kts
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.jamal-wia:kmptoolkit-audio-recorder:<version>")
        }
        commonTest.dependencies {
            // optional, see 06-testing.md
            implementation("io.github.jamal-wia:kmptoolkit-audio-recorder-testing:<version>")
        }
    }
}
```

`kmptoolkit-core` and `kmptoolkit-files` come along as `api` dependencies. With the BOM, name
`io.github.jamal-wia:kmptoolkit-bom` as a `platform` in every source set and drop the versions.

## 2. Set up your app, per platform

The library declares no permission, no manifest entry and no `Info.plist` key. Add what you use.

### Android

```xml
<uses-permission android:name="android.permission.RECORD_AUDIO" />      <!-- always, also for device audio; ask at run time -->
<uses-permission android:name="android.permission.MODIFY_AUDIO_SETTINGS" /> <!-- communication mode, Bluetooth headset -->
<!-- Recording while the app is not visible: a foreground service you run yourself -->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION" />  <!-- device audio -->

<!-- inside <application>: your own service, with the types you need -->
<service
    android:name=".RecordingService"
    android:exported="false"
    android:foregroundServiceType="microphone|mediaProjection" />
```

Without a `microphone` foreground service, Android silences a backgrounded recording (`MicrophoneSilenced`, API 29+).
Start that service while your app is visible: Android 11+ gives a service started from the background no microphone,
and Android 14 refuses to start it.

By the Android documentation the library's Bluetooth routing needs no `BLUETOOTH_CONNECT` (not verified on a device).
On API 33+ your service's notification needs `POST_NOTIFICATIONS` to be visible. A service to copy is in
[the guide](03-guide.md#recording-in-the-background).

Device audio also needs your own `MediaProjection` consent flow and, from Android 10, a running foreground service of
type `mediaProjection` before you call `getMediaProjection`. From Android 14, start that service after the user has
given consent.

### iOS

```xml
<key>NSMicrophoneUsageDescription</key>
<string>Records your voice notes.</string>
<!-- only to keep recording in the background or with the screen off -->
<key>UIBackgroundModes</key>
<array><string>audio</string></array>
```

Without the usage description iOS terminates the app. Ask for the permission yourself before `prepare()`
(`kmptoolkit-permission` does it with `CommonPermission.Microphone`). A broadcast
extension needs an App Group on the app and on the extension, see [the guide](03-guide.md#broadcast-extension-ios).

### Desktop JVM

- macOS: `NSMicrophoneUsageDescription` in the launching application's bundle; under the hardened runtime the
  `com.apple.security.device.audio-input` entitlement; `NSAudioCaptureUsageDescription` for device audio. macOS ends
  a process that asks without the keys, so the recorder does not ask in a packaged app that lacks them (see the
  [platform notes](05-platform-notes.md#macos-native-jdk-22)).
- Windows: the "Let desktop apps access your microphone" privacy switch must be on.
- Linux: nothing to declare. The native host needs `libpulse.so.0` and a PulseAudio or PipeWire server.
- JDK 21 gives the microphone through Java Sound only. JDK 22+ adds the native hosts: CoreAudio (macOS), WASAPI
  (Windows) and PulseAudio (Linux); start the JVM with `--enable-native-access=ALL-UNNAMED`.

## 3. Create the recorder

```kotlin
val recorder: AudioRecorder = createAudioRecorder(context)   // androidMain
val recorder: AudioRecorder = createAudioRecorder()          // iosMain and jvmMain
```

Swift code cannot build a `RecordingRequest` comfortably: Kotlin/Native exports no default arguments and passes
`Duration` as an opaque number. Build requests in Kotlin, in a shared view model or a small function Swift calls.

## 4. Record

```kotlin
suspend fun record(recorder: AudioRecorder): RecordingResult? {
    val request = RecordingRequest(outputs = RecordingOutputs(files = listOf(WavOutput())))
    when (val prepared = recorder.prepare(request)) {
        is RecorderResult.Success -> Unit
        is RecorderResult.Failure -> { handle(prepared.error); return null }
    }
    recorder.start().errorOrNull()?.let { handle(it); recorder.cancel(); return null }
    delay(3.seconds)                 // in a real app: until the user stops
    return recorder.stop().getOrNull()
}
```

`prepare`, `stop` and `cancel` suspend; `start`, `pause` and `resume` do not. A file output without a `path` is named
under the app's private files directory (Android `filesDir`, iOS `Documents`, the user data directory on desktop) and
the file name is in `PreparedRecording.files` and `RecordingResult.files`.

## 5. Show it on screen

```kotlin
val state: RecorderState by recorder.state.collectAsState()
val elapsed: Duration by recorder.elapsed.collectAsState()

when (val current = state) {
    is RecorderState.Recording -> RecordingUi(elapsed)
    is RecorderState.Completed -> PlaybackUi(current.result)
    is RecorderState.Interrupted -> PlaybackUi(current.result)   // the system ended it; may be empty
    is RecorderState.Failed -> ErrorUi(current.error)            // current.partial may hold files
    else -> IdleUi()
}
```

## 6. Release it

```kotlin
recorder.release()   // not suspending, safe from teardown code; idempotent
```

`release()` of an active recording keeps its files but returns before they are closed: call `stop()` first when you need
the file at once.
