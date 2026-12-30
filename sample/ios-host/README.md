# Audio Lab (iOS host)

The iOS host of the Audio Lab screen (`:sample:shared`), for the audio device checks and
the permission explanation checks (*Permissions* at the top) and the alarm ringing screen (*Alarms*). Three targets:

- `AudioLab`, the app: framework `SampleShared`, built by `:sample:shared`.
- `AudioLabBroadcast`, the broadcast upload extension (device audio of other apps): framework `SampleBroadcast`, built by
  `:sample:broadcast`. It is separate from the screen so that the extension stays under its memory cap.
  It also writes its own WAV and FLAC files into the `broadcast` directory of the App Group (`SampleHandler.swift`).

- `AlarmLabWidget`, the widget extension AlarmKit needs for a snooze or a countdown: the template of the ringing
  guide, without Kotlin. The alarm buttons' App Intents are in the app (`AlarmIntents.swift`).

The first two targets run Gradle from a build phase, so Gradle, a JDK and the Android SDK must be available to Xcode.

## Run

1. Open `AudioLab.xcodeproj`.
2. On a device, choose your team in *Signing & Capabilities* for all three targets. The App Group
   `group.io.github.jamal-wia.kmptoolkit.sample` must be registered for the team; if you use another name, change it in
   both `.entitlements` files, `SampleHandler.swift` and `IosLabPlatform.kt`.
3. Run the `AudioLab` scheme.

Command line, simulator:

```bash
xcodebuild -project sample/ios-host/AudioLab.xcodeproj -scheme AudioLab -sdk iphonesimulator \
  -destination "generic/platform=iOS Simulator" build
```

Both Xcode configurations link the debug Kotlin frameworks; the lab is never shipped.

The simulator has no broadcast picker and no Bluetooth, so those rows need a device.
