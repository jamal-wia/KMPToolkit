# Sample app and Audio Lab

`:sample` is the Android app. Its *Audio Lab* button, the desktop run of `:sample:shared` and the iOS host
([`ios-host/`](ios-host/README.md)) show one screen with the checklist of the audio device checks.

## Permission explanations

The *Permission explanations* button (Android), or *Permissions* at the top of the iOS host, opens a screen with one flow per
permission and a dialog for every explanation moment, followed by a checklist with one row per moment. Android and iOS
only: `kmptoolkit-permission` has no desktop target.

## Alarm ringing

The *Alarm ringing* button (Android), or *Alarms* at the top of the iOS host, opens a screen over
`kmptoolkit-scheduler` and `kmptoolkit-scheduler-ringing`: two alarms with a chosen delay and options, stop, snooze,
cancel, readiness, the alarm permissions and an event log that outlives the process. Android also shows the built-in
ringing screen, restyled for the light and the dark theme; iOS adds what only AlarmKit has. A reboot drops the alarms: the sample stores none, while a real app
must [schedule them again](../docs/kmptoolkit-scheduler-ringing/03-guide.md#android-after-a-reboot). The manifest permissions and
`Info.plist` keys it needs are the sample's own: the libraries declare none. Android and iOS only.

## Desktop

```bash
./gradlew :sample:shared:run                              # JDK 25, native backends available
./gradlew :sample:shared:run -Paudiolab.jdk=21            # JDK 21, Java Sound only (rows M1, W1, L1)
./gradlew :sample:shared:run -Paudiolab.backend=JAVA_SOUND # Java Sound on JDK 25
./gradlew :sample:shared:runDistributable                 # the packaged app
```

On macOS use `runDistributable` for rows M1c, M2, M2a, M3, M3a, M3b, M4, M7 and M11 of `RELEASING.md`. A JVM started by `run` asks for the privacy permissions as the
terminal or IDE that started it; only the packaged app carries the lab's own `NSMicrophoneUsageDescription` and
`NSAudioCaptureUsageDescription`.

Packaging refuses a Homebrew JDK on macOS. If `runDistributable` says so, pass `-Paudiolab.javaHome=<another JDK 25>`
or `-Pcompose.desktop.packaging.checkJdkVendor=false`.
