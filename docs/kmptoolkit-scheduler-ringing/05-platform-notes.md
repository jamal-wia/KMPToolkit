# Platform notes

## iOS

- AlarmKit needs iOS 26. The module links it weakly, so the app still runs on older versions, where alarm clocks fall
  back or fail.
- The app declares `NSAlarmKitUsageDescription`. The library declares nothing and shows no prompt from `schedule`.
- An alarm with a snooze or a countdown needs a [widget extension](03-guide.md#widget-extension-ios). The library sees
  that the app has a widget extension, not that it declares the alarm's Live Activity.
- AlarmKit overrides silent mode and Focus.
- Use one Kotlin framework for the module in an app: two frameworks that both contain it define the same Swift classes
  twice.
- A custom sound (`soundFileName`) may not repeat on some iOS versions; the default sound does.
- The system limits the number of alarms per app and publishes no number.
- A countdown before the alert and the snooze of the same timer look alike to AlarmKit. A replacement therefore removes
  a timer that is counting down, snoozed or not.
- Removing an alarm that the system refuses to remove is logged; the alarm may still alert.
