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
- A countdown before the alert and a snooze look alike to AlarmKit. A fixed date tells them apart. For a timer or a
  one-time time of day with a pre-alert it does not, so a replacement removes such a countdown, snoozed or not.
- Pausing the countdown before the alert makes the alert later than the fixed date says. Once that original time has
  passed, the paused alarm counts as snoozed: a replacement or `AlarmScheduler.cancel` leaves it, and it still rings.
  Call `AlarmRinging.cancel` first.
- When the system will not list the alarms, `cancel` removes every slot of the id, while `stop`, `snooze`, `pause` and
  `resume` do nothing and log, and the flows emit nothing.
- Button text is black on a light tint and white otherwise.
- Removing an alarm that the system refuses to remove is logged; the alarm may still alert.
