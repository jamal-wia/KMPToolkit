# kmptoolkit-notification — Guide

Scenarios in the order you are likely to meet them, and the mistakes each one invites.

## Ids: one string, three jobs

`post(id, ...)` uses your id as the replace key, the cancel key, and the key of everything tapping
the notification sends. On both platforms the string itself is the key — Android's notification tag,
iOS's request identifier — so two different ids are always two notifications. Two rules follow:

- **Re-post the same id to update.** A progress notification is one id posted many times, not many
  notifications.
- **Use a different id per concurrently visible thing.** Two downloads showing at once are two ids.

The id is never shown to the user and never leaves the device. It **must not be blank** — that is
the one thing `post` throws for (`IllegalArgumentException`), because it is a bug rather than a
device state, and because the platforms disagree about it destructively: Android would quietly
accept it as one more tag, iOS would take the process down.

## Channels

A channel is created on the first post that mentions it, and it is the **user's** afterwards. That
is a platform rule, not a library choice, and it has one consequence worth internalising:

> Changing `importance` or `sound` on a `NotificationChannelSpec` you have already shipped does
> nothing on Android. Deleting the channel and re-creating it under the same id does nothing either
> — the platform restores the user's settings.

So decide the split up front, and split by *how the user would want to control it*: "Downloads"
(quiet) and "Messages" (alerting) are two channels, because a user who mutes one probably still
wants the other. If you genuinely must change a channel's behaviour later, ship a **new id** and
accept that the old one lingers in settings until the user clears data.

`name` and `description` *are* updated on an existing channel, so localising them later works.

**Creating channels up front, and retiring one.** On Android, `NotificationChannels.ensure(context,
spec)` creates a channel without posting anything — call it at startup for every channel you have,
and a user opening your notification settings on day one sees all of them, in the app's language.
`NotificationChannels.delete(context, id)` removes one you have replaced with a new id, so the old
row does not linger in settings next to its successor:

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        NotificationChannels.delete(this, "reminders")          // shipped with the wrong sound
        listOf(remindersV2, downloads).forEach { NotificationChannels.ensure(this, it) }
    }
}
```

Both are required parameters. This library has no copy of its own — see
[`docs/01-architecture.md`](../01-architecture.md).

## Progress notifications

```kotlin
suspend fun onBytes(downloaded: Long, total: Long) {
    notifier.post(
        id = "download",
        notification = LocalNotification(
            title = strings.downloading,
            body = strings.percent(percent),
            channel = downloadsChannel,          // NotificationImportance.Low
            progress = NotificationProgress.Determinate(percent),
            ongoing = true,                      // not swipeable while it runs
        ),
    )
}

suspend fun onFinished() {
    notifier.post(
        id = "download",                          // same id: replaces the progress notification
        notification = LocalNotification(
            title = strings.downloadComplete,
            body = strings.fileName,
            channel = downloadsChannel,
            progress = null,                      // no bar any more
            ongoing = false,
            contentExtras = mapOf("screen" to "downloads"),
        ),
    )
}
```

Call `post` as often as you like. The module suppresses a determinate update that would not move the
bar, returning `NotificationResult.Coalesced`, under two limits configured on `NotificationConfig`:

1. **Bucket** (`progressBucketPercent`, default 10) — the update is in the same tenth as the last
   one actually posted. A 0..100 run posts at most `ceil(100 / progressBucketPercent) + 1` frames
   (eleven for the default 10; five for a width of 30, because the never-suppressed terminal 100% frame
   always posts).
2. **Rate** (`minProgressInterval`, default 500 ms) — less than that has elapsed since the last post
   for this id.

Two updates always get through, whatever the limits say:

- anything that is not `Determinate` — `null` or `Indeterminate`, which is what a terminal frame
  looks like;
- a `Determinate(100)`.

Both then reset the id's state, so the next run starts fresh. That is what makes "post the completed
frame with `progress = null`" safe rather than a rule you have to remember — but posting the final
frame *with* a percentage is safe too, because 100 is never suppressed.

**A frame that says something new is not held back by the bucket.** An update whose title, body,
buttons or options differ from the frame showing is posted even inside the same bucket — "Downloading
page 2" replaces "page 1" without waiting for the bar to move. The rate limit still applies to it, so a
body that repeats the percentage (as in the example above) is posted at most every
`minProgressInterval`, not on every step. Keep posting as progress arrives: the next frame after the
interval carries the latest text.

**A source that stalls shows its last posted frame.** Frames suppressed by the bucket or the rate limit
are dropped, not retried later: the notifier has no timer of its own. If a source posts 10%, then
20-40% inside `minProgressInterval`, and then goes silent, the bar stays at 10% for the whole stall.
A source that can pause should re-post its current progress after `minProgressInterval`. A terminal or
100% frame is never suppressed, so a finished run always ends correctly.

**Cancel and concurrent posts.** `cancel(id)` and `cancelAll()` are ordered against a post of the same id
that is still in flight: a notification that was being built when you cancelled does not appear
afterwards, and a post that a newer one for the id (typically the terminal "Done") has overtaken is
dropped (`Coalesced`) rather than shown on top of it. A cancelled in-flight post is `Coalesced` too. A post counts as in flight from the moment `post` is
called, including while it still waits for the permission check. All of this holds per `Notifier` instance. Coalescing state is per instance too: a `cancel` made through another
instance is, to this one, like a swipe; a same-bucket frame afterwards can answer `Coalesced` with nothing showing,
until the bar crosses a bucket, the content changes, or the id has been quiet for the abandoned-run horizon. Posts for one id should still come from one
coroutine at a time; that ordering is up to the caller.

**Abandoned runs.** A run that ends without a terminal frame and without a `cancel` (a failed
download, a notification the user swiped away: the library is never told about a swipe) leaves its
bar position behind. The notifier forgets such a position by itself once the id has been quiet, meaning
no frame for it was posted or suppressed by coalescing, for far longer than any sensible rate limit (the larger of 120 times `minProgressInterval` and ten
minutes), so an app that posts under a fresh id per run does not accumulate state. That horizon is a band, not an instant: the notifier looks for quiet ids at most once per tenth of the horizon, and only when a frame arrives, so a position is certainly still there while the id has been quiet for the horizon or less, certainly gone once it has been quiet for the horizon plus a tenth of it, and may go at any moment in between. At the default `minProgressInterval` of 500 ms the horizon is ten minutes, so a position is forgotten somewhere between ten and eleven minutes of quiet. The only visible
effect is that a very late frame for a forgotten id is posted, like the first frame of any run. A run that keeps posting, even frames that are all suppressed inside one bucket, is never forgotten, however long it lasts: the frame last shown stays the one a later frame is judged against, and the one a refused frame falls back to.

**Do not build your own throttle on top.** A caller that only posts every 5% just gets a coarser bar;
the module is already bounding the rate.

**What a suppressed frame still costs.** Coalescing decides the *result* last, so that a redundant
frame can never mask a real failure — a permission revoked mid-download is reported as
`PermissionDenied`, not as `Coalesced`. That ordering is not free: every frame, suppressed or not,
still runs the permission check, the app-level toggle check and one channel read on Android, and one
authorization check on iOS. What a suppressed frame skips is the work that could not have changed
the answer — the persisted channel write, building the notification, and the post itself. In
practice that is a handful of cheap calls per frame on the calling coroutine; if you are posting
from a tight per-byte loop, throttling your own *call site* is still the cheapest option, and the
module's limits then act as a safety net rather than the primary brake.

**iOS has no progress bar.** `progress` there only drives coalescing. If the percentage must be
visible on iOS, put it in `body` — as the example does.

## The tap target

`contentExtras = null` (the default) means the notification does nothing when tapped. That is right
for a progress notification.

Any non-null map — including an empty one — makes it open your app:

- **Android**: the launcher activity is launched with each entry as a string extra, with
  `CLEAR_TOP | SINGLE_TOP` so an already-running activity gets `onNewIntent` instead of being
  recreated. Read the extras there and route.
- **iOS**: ignored. A tap goes to your `UNUserNotificationCenterDelegate`; routing there is Swift
  code that reads `userInfo`, which this module does not set. This is the one field where the two
  platforms genuinely do not meet, and pretending otherwise would mean the library owning your app
  delegate.

## Action buttons

Buttons need something that survives your process being killed, and it is different on each
platform. The library builds the part it can and names the part it cannot.

**Android.** Declare a manifest receiver for the broadcast the module fires:

```xml
<receiver android:name=".NotificationActionReceiver" android:exported="false">
    <intent-filter>
        <action android:name="${applicationId}.KMPTOOLKIT_NOTIFICATION_ACTION" />
    </intent-filter>
</receiver>
```

```kotlin
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val actionId: String = NotificationActionIntent.actionId(intent) ?: return
        val notificationId: String? = NotificationActionIntent.notificationId(intent)
        when (actionId) {
            "cancel" -> DownloadService.cancel(context, notificationId)
        }
    }
}
```

The action string is derived from **your** application id, so two apps built on this library never
receive each other's taps. Override it with `NotificationConfig(actionBroadcastAction = ...)` if you
already have a receiver of your own; `NotificationActionIntent.defaultAction(context)` returns the
derived value if you want to assert in a test that your manifest and the notifier agree.

It must be a *manifest* receiver. A receiver registered in code, or a callback held by the library,
is gone exactly when a notification button is most likely to be tapped.

**iOS.** Register the category once, at app start, with your own action identifiers:

```swift
let cancel = UNNotificationAction(identifier: "cancel", title: cancelTitle, options: [])
let category = UNNotificationCategory(identifier: "download", actions: [cancel], intentIdentifiers: [])
UNUserNotificationCenter.current().setNotificationCategories([category])
```

and name it on the notification:

```kotlin
LocalNotification(
    /* ... */
    actions = listOf(NotificationAction(id = "cancel", label = strings.cancel)),  // Android
    iosCategoryId = "download",                                                   // iOS
)
```

The library never calls `setNotificationCategories`, because that call replaces your app's *entire*
category set — a library doing it would silently delete categories registered by your own code or
another SDK.

Give the category's action identifiers the same values as your `NotificationAction.id`s, and the
code that handles a tap converges on one `when` on both platforms.

## Presentation options (Android)

`post` has a three-argument form taking `NotificationOptions`. Everything in it is Android behavior;
iOS ignores it.

**A reminder that must sound every time.** Re-posting an id that is still showing updates it
silently by default — right for a progress bar, wrong for a reminder the user left in the shade,
which would then swallow the next one without a sound. Turn that off for such a notification:

```kotlin
notifier.post("lesson-reminder", reminder, NotificationOptions(alertOnce = false))
```

**Swiping away does something.** A `dismissAction` sends, when the notification is swiped away, the
same broadcast a button with that action sends, so your receiver handles both in one branch. Pair
it with the media layout to put the button in the collapsed row as well:

```kotlin
val stop = NotificationAction(id = "stop-adhan", label = strings.stop)
notifier.post(
    "adhan",
    LocalNotification(/* ... */ actions = listOf(stop)),
    NotificationOptions(
        dismissAction = stop,
        mediaStyle = true,
        actionIcons = mapOf(stop.id to NotificationIcon.AndroidDrawable(R.drawable.ic_stop)),
    ),
)
```

A button needs an icon in that collapsed row — Android draws an empty button otherwise — which is
what `actionIcons` is for. On a phone's expanded notification Android does not draw action icons at
all.

## Foreground services (Android)

A foreground service must call `startForeground(id, notification)` within seconds of starting, with a
real `android.app.Notification` and a bare `Int` — no tag. Everything else `Notifier` posts is keyed
by your string id as the tag, so a notification the service starts with needs an `Int` of its own,
chosen by you: only your app knows which numbers its other code already uses. Declare the pair once,
build the service's notification with it, and give it to the notifier, which then posts and cancels
that id under the `Int` instead of the tag:

```kotlin
val PLAYBACK = ForegroundNotificationId(id = "playback", platformId = 1001)

class PlaybackService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            PLAYBACK.platformId,
            buildForegroundNotification(this, PLAYBACK, nowPlaying, config, options),
        )
        return START_NOT_STICKY
    }
}

// wherever the notifier is built:
val notifier = createNotifier(context, permissions, config, foregroundIds = setOf(PLAYBACK))

// later, from anywhere — updates the service's notification in place:
notifier.post("playback", nowPlaying.copy(body = nextTrack), options)
```

End a run with a terminal frame or `cancel(id)` before the service starts the next one: the service's
starting frame is shown without the notifier knowing, so if a run was abandoned and the service starts
again within the abandoned-run horizon, a frame in the old bar position can answer `Coalesced` while the
tray still shows the service's starting frame.

Leave an id out of `foregroundIds` and its `post` shows a *second* notification beside the service's,
under the tag. Two entries may not share an id or a `platformId`. `ForegroundNotificationId` exists
only on Android: iOS has no foreground services.

Pass the same `NotificationConfig` the notifier was created with — its broadcast action is what the
buttons carry. The built notification is always `ongoing`, and building it runs none of the post
gates: a service has to call `startForeground` either way. The later `post` does run them — on API 33+
without `POST_NOTIFICATIONS` it returns `PermissionDenied` and the service's notification keeps
showing what it started with (the platform still shows a foreground service's notification in the
task manager). An icon that does not resolve is rejected when building, with
`IllegalArgumentException`, rather than crashing `startForeground`.

## Updating from 2.x

3.0 changed how a notification is identified on Android. 2.x posted every id untagged, under its
masked `String.hashCode()` — so two ids with equal hashes (`"Aa"` and `"BB"`) replaced and cancelled
each other, and their taps and buttons shared one `PendingIntent`. 3.0 posts under the id itself as
the tag. What that means for an app updated in place:

- **Notifications posted by 2.x cannot be removed by a plain tagged cancel**, because 2.x posted them
  under a different key. The 3.x notifier therefore also removes the old untagged copy: `cancel(id)`
  cancels the hashed `Int` 2.x used for that id, and the first `post(id)` of each id in a process does
  the same, so an update does not leave the 2.x copy showing next to the new one. `cancelAll` clears
  everything, old and new. This sweep is a migration aid for the 3.x line and goes in a future major release; a 2.x
  notification still showing by then needs `cancelAll`.
- **The sweep skips a `platformId` of your `foregroundIds`**, so if you keep a service's old number
  by choosing `notificationIdOf`'s 2.x value as its `platformId`, the live notification is not
  swept away.
- **`notificationIdOf` is gone.** Replace `startForeground(notificationIdOf(id), build…(this, id, …))`
  with a `ForegroundNotificationId` as in [Foreground services](#foreground-services-android), and
  pass it to `createNotifier`'s `foregroundIds`.
- **The sweep can only hit what shares the old number.** It cancels untagged notifications only; one
  your own code posts untagged through `NotificationManager` under the very `Int` an id of yours
  hashed to in 2.x would be removed with it.

## Deciding what to do about a result

| Result | What happened | A reasonable response |
|---|---|---|
| `Posted` | handed to the platform | nothing |
| `Coalesced` | suppressed as a redundant progress update, or overtaken by a `cancel` / newer post of the same id | nothing |
| `PermissionDenied` | no runtime grant (Android 13+ / iOS) | prompt, at a moment the user expects |
| `NotificationsDisabled` | app-level toggle is off (Android) | offer a link to system settings |
| `ChannelBlocked` | that channel, or its group, is muted (Android 8+) | offer a link to that channel's settings |
| `Failed` | icon that does not resolve, framework refusal | log it; it is a bug, not a user state |

To explain a muted channel before posting, use
[`CommonPermission.NotificationChannel` in a permission flow](../kmptoolkit-permission/03-guide.md#notification-channels-and-nfc).

None of these is a string to show a user, and none of them is thrown — the only exception `post`
raises is for a blank `id`, above. Both are deliberate.

## Common mistakes

- **Treating `Coalesced` as a failure.** It means the previous frame is still correct.
- **A decorator that forwards only the two-argument `post`.** The three-argument form then falls back
  to the interface default and drops the options silently. Forward both.
- **Posting the completed frame under a new id.** The progress notification stays on screen forever
  next to it. Same id, always.
- **A channel per notification.** Channels are user-facing settings rows, not tags. A handful per
  app is the intended scale.
- **Deriving an id from something that can be empty.** `post(order.id, ...)` throws when `order.id`
  is blank; give it a prefix (`"order-" + order.id`) or validate upstream.
- **Expecting `ongoing = true` to survive on iOS.** It does not exist there; the notification is
  dismissible.
- **Building the notification's copy inside shared code from a hardcoded string.** The module takes
  already-localized text precisely so your existing localization pipeline stays in charge.
- **Assuming a full-colour icon renders.** Android draws the small icon as a silhouette from its
  alpha channel; a photo becomes a white square.

## Read next

- [`04-api-reference.md`](04-api-reference.md) — every public symbol
- [`05-platform-notes.md`](05-platform-notes.md) — what each platform does with a channel, and the manifest
- [`06-testing.md`](06-testing.md) — asserting all of the above without a device
