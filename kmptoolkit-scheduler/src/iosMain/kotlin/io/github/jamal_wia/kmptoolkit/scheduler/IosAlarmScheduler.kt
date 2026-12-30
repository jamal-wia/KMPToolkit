package io.github.jamal_wia.kmptoolkit.scheduler

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.timeIntervalSince1970
import platform.UserNotifications.UNAuthorizationStatusDenied
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationSettings
import platform.UserNotifications.UNNotificationSound
import platform.UserNotifications.UNTimeIntervalNotificationTrigger
import platform.UserNotifications.UNUserNotificationCenter
import kotlin.coroutines.resume

/**
 * Creates the iOS [AlarmScheduler], backed by `UNUserNotificationCenter`.
 *
 * Unlike Android there is no handler list: iOS runs none of your code at fire time, the OS simply
 * presents the notification you pre-scheduled. Everything the user will see must therefore be in
 * the [ScheduledAlarm] at schedule time.
 *
 * Requesting notification authorization is the app's job and is not done here — this module never
 * shows a system prompt on your behalf. Scheduling while authorization is denied returns
 * [AlarmScheduleResult.Failed] with [AlarmFailure.NotificationPermissionDenied] instead of arming
 * a notification the OS would discard.
 *
 * @param soundResolver maps a channel id to a bundled sound filename; defaults to "always the
 *   platform default sound".
 * @param config identifiers written into the notification's `userInfo`; see [AlarmSchedulerConfig].
 *   Its `alarmIntentScheme` is Android-only and ignored here.
 * @param alarmClockEngine arms [AlarmDelivery.AlarmClock] alarms; without one they are
 *   [AlarmClockUnavailable.NotConfigured] and fall back or fail as their [AlarmClockFallback] says.
 *   An engine's alarms are removed only through a scheduler that has it: cancel them before an app
 *   stops passing one.
 */
public fun createAlarmScheduler(
    soundResolver: AlarmSoundResolver = AlarmSoundResolver { null },
    config: AlarmSchedulerConfig = AlarmSchedulerConfig(),
    alarmClockEngine: AlarmClockEngine? = null,
): AlarmScheduler = IosAlarmScheduler(soundResolver, config, SystemNotificationCenter, alarmClockEngine)

/**
 * `UNUserNotificationCenter` implementation.
 *
 * [ScheduledAlarm.id] is the notification-request identifier verbatim, so re-adding one id replaces
 * its pending request and cancelling removes exactly it — no request-code mapping is needed as on
 * Android. The identifier space is shared with `kmptoolkit-notification`, whose `post` and `cancel`
 * of the same id replace or remove the request.
 *
 * One id is one alarm across the notification and the [AlarmClockEngine]: the new one is armed first,
 * then the other kind is removed, so a refused replacement leaves the earlier alarm armed.
 */
internal class IosAlarmScheduler(
    private val soundResolver: AlarmSoundResolver,
    private val config: AlarmSchedulerConfig,
    private val center: NotificationCenterPort,
    private val engine: AlarmClockEngine? = null,
) : AlarmScheduler {

    override suspend fun schedule(alarm: ScheduledAlarm): AlarmScheduleResult {
        // The whole call is one critical section under a process-wide lock (createAlarmScheduler
        // returns a new instance per call), and so are cancel and cancelAll: concurrent calls for one
        // id apply whole, one after the other, exactly as the contract says. Without it a cancel that
        // ran while schedule was still awaiting the authorization status removed nothing and the
        // alarm was armed right after. Requests added by code outside this library are still not
        // serialised with it.
        //
        // The alarm is copied before the lock: the caller may edit or reuse its payload map while
        // this call waits behind another one, and the request armed is the alarm passed at the call.
        val snapshot: ScheduledAlarm = alarm.copy(payload = alarm.payload.toMap())
        return scheduleLock.withLock {
            when (val delivery: AlarmDelivery = snapshot.delivery) {
                AlarmDelivery.Standard -> scheduleStandard(snapshot)
                is AlarmDelivery.AlarmClock -> scheduleAlarmClock(snapshot, delivery.whenUnavailable)
            }
        }
    }

    private suspend fun scheduleAlarmClock(
        alarm: ScheduledAlarm,
        whenUnavailable: AlarmClockFallback,
    ): AlarmScheduleResult {
        val unavailable: AlarmClockUnavailable = if (engine == null) {
            AlarmClockUnavailable.NotConfigured
        } else {
            // Needs neither the notification permission nor one of the pending-request places.
            val refusal: AlarmClockUnavailable? = engine.schedule(alarm)
            if (refusal == null) {
                // Not cancellable: the id must not stay armed twice.
                withContext(NonCancellable) { center.remove(listOf(alarm.id)) }
                return AlarmScheduleResult.AlarmClock
            }
            refusal
        }
        return when (whenUnavailable) {
            AlarmClockFallback.Fail ->
                AlarmScheduleResult.Failed(AlarmFailure.AlarmClockNotAvailable(unavailable))

            AlarmClockFallback.Standard -> when (val standard: AlarmScheduleResult = scheduleStandard(alarm)) {
                is AlarmScheduleResult.StandardArmed -> AlarmScheduleResult.FellBack(unavailable, standard)
                else -> standard
            }
        }
    }

    /** Arms the notification and, once it is armed, removes an engine alarm of the id. */
    private suspend fun scheduleStandard(alarm: ScheduledAlarm): AlarmScheduleResult {
        if (center.isAuthorizationDenied()) {
            return AlarmScheduleResult.Failed(AlarmFailure.NotificationPermissionDenied)
        }

        // iOS keeps only the soonest-firing 64 pending requests and silently discards the rest,
        // reporting no error from `add`. Refuse up front instead of claiming `Exact` for a request
        // that may never fire. A request that replaces an already-pending identifier does not grow
        // the pending set, so it is not counted.
        val otherPending: Int = center.pendingIdentifiers().count { it != alarm.id }
        if (otherPending >= PENDING_REQUEST_CAP) {
            return AlarmScheduleResult.Failed(
                AlarmFailure.PlatformError(
                    "iOS keeps at most $PENDING_REQUEST_CAP pending local notifications per " +
                        "app; cancel one before scheduling another",
                ),
            )
        }

        val request: UNNotificationRequest = UNNotificationRequest.requestWithIdentifier(
            identifier = alarm.id,
            content = contentFor(alarm),
            trigger = triggerFor(alarm.fireAtEpochMillis),
        )
        // The center accepts the request when it is handed over; only its answer arrives later.
        // A cancellation that lands while that answer is awaited would otherwise leave the
        // request pending behind a caller that was told the call did not happen (and, for a
        // replacement, the old request is already gone), so the request is removed before the
        // cancellation propagates. A pending list is cheap to repair, a ghost alarm would fire.
        val error: NSError? = try {
            center.add(request)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { center.remove(listOf(alarm.id)) }
            throw cancelled
        }
        if (error != null) {
            return AlarmScheduleResult.Failed(AlarmFailure.PlatformError(error.localizedDescription))
        }
        cancelInEngine(listOf(alarm.id))
        return AlarmScheduleResult.Exact
    }

    override suspend fun cancel(id: String) {
        scheduleLock.withLock { remove(listOf(id)) }
    }

    override suspend fun cancelAll(ids: Collection<String>) {
        // Copied now, not after the lock is won: the caller may edit its collection while this
        // call waits behind a schedule in flight.
        val snapshot: List<String> = ids.toList()
        if (snapshot.isEmpty()) return
        scheduleLock.withLock { remove(snapshot) }
    }

    /** Both kinds, as one step: a cancellation of the caller does not leave one of them armed. */
    private suspend fun remove(ids: List<String>) {
        withContext(NonCancellable) {
            center.remove(ids)
            cancelInEngine(ids)
        }
    }

    /**
     * Not cancellable, and never fails: it runs after the other kind was armed or removed, so a throw
     * would report a failure for a call that already took effect. An engine that throws against its
     * contract may leave its alarm armed; the next schedule or cancel of the id asks it again.
     */
    private suspend fun cancelInEngine(ids: List<String>) {
        val engine: AlarmClockEngine = engine ?: return
        withContext(NonCancellable) {
            try {
                engine.cancel(ids)
            } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
                println("KmpToolkitScheduler: the alarm clock engine failed to cancel $ids: $failure")
            }
        }
    }

    private fun contentFor(alarm: ScheduledAlarm): UNMutableNotificationContent =
        UNMutableNotificationContent().apply {
            setTitle(alarm.notification.title)
            setBody(alarm.notification.body)
            // iOS has no channels, so the sound is resolved per notification from the channel id
            // the alarm carries, falling back to the platform default.
            setSound(toSound(soundResolver.soundFor(alarm.notification.channelId)))
            // The payload goes in as-is, at the top level, because this dictionary is all a tap
            // handler ever receives. Populated with the same keys a remote push carries, a tapped
            // local notification is indistinguishable from a tapped push and one handler serves
            // both. The alarm's own id and type ride alongside under the configured keys.
            setUserInfo(
                alarm.payload + mapOf(
                    config.alarmIdKey to alarm.id,
                    config.alarmTypeKey to alarm.type,
                ),
            )
        }

    private fun triggerFor(fireAtEpochMillis: Long): UNTimeIntervalNotificationTrigger {
        val nowEpochMillis: Long = (NSDate().timeIntervalSince1970 * MILLIS_PER_SECOND).toLong()
        return UNTimeIntervalNotificationTrigger.triggerWithTimeInterval(
            triggerIntervalSeconds(fireAtEpochMillis, nowEpochMillis),
            false,
        )
    }

    /** A bundled custom sound by name, or the platform default when the channel resolves to none. */
    private fun toSound(soundFileName: String?): UNNotificationSound =
        soundFileName?.let { UNNotificationSound.soundNamed(it) } ?: UNNotificationSound.defaultSound
}

/**
 * For a mechanism outside [AlarmScheduler] that arms an alarm under a scheduler id: runs [arm] and, when
 * it reports success (`null`), removes the pending notification of [id]. Both happen under the
 * scheduler's lock, so no schedule or cancel comes in between. [arm] must not call an [AlarmScheduler]
 * (it would wait for that lock forever); a refusal or an exception leaves the notification armed.
 */
@ToolkitInternalApi
public suspend fun replacePendingNotification(
    id: String,
    arm: suspend () -> AlarmClockUnavailable?,
): AlarmClockUnavailable? = replacePendingNotification(id, SystemNotificationCenter, arm)

internal suspend fun replacePendingNotification(
    id: String,
    center: NotificationCenterPort,
    arm: suspend () -> AlarmClockUnavailable?,
): AlarmClockUnavailable? = scheduleLock.withLock {
    val refusal: AlarmClockUnavailable? = arm()
    // Not cancellable: the id must not stay armed twice.
    if (refusal == null) withContext(NonCancellable) { center.remove(listOf(id)) }
    refusal
}

/**
 * Serialises every schedule, cancel and cancelAll - the cap check with the add, and a cancel with a
 * schedule of the same id - across every scheduler instance in the process.
 */
private val scheduleLock: Mutex = Mutex()

/** The most pending local notifications iOS keeps per app; anything beyond is silently discarded. */
internal const val PENDING_REQUEST_CAP: Int = 64

/**
 * The slice of `UNUserNotificationCenter` the scheduler uses, so the cap pre-check can be tested
 * against a fake center without an app bundle or an authorization state.
 */
internal interface NotificationCenterPort {
    /**
     * Denied is the only status worth refusing on. `NotDetermined` and `Provisional` are not: the
     * app may still ask, and provisional authorization does deliver quietly — refusing either would
     * throw away an alarm the OS would have honored.
     */
    suspend fun isAuthorizationDenied(): Boolean

    /** Identifiers of every request currently pending. */
    suspend fun pendingIdentifiers(): List<String>

    /** `addNotificationRequest`, awaited: the returned [NSError] is `null` on success. */
    suspend fun add(request: UNNotificationRequest): NSError?

    /** Removes the pending requests with these identifiers. */
    suspend fun remove(ids: List<String>)
}

/** The real center. */
internal object SystemNotificationCenter : NotificationCenterPort {
    private val center: UNUserNotificationCenter
        get() = UNUserNotificationCenter.currentNotificationCenter()

    override suspend fun isAuthorizationDenied(): Boolean =
        suspendCancellableCoroutine { continuation ->
            center.getNotificationSettingsWithCompletionHandler { settings: UNNotificationSettings? ->
                continuation.resume(settings?.authorizationStatus == UNAuthorizationStatusDenied)
            }
        }

    override suspend fun pendingIdentifiers(): List<String> =
        suspendCancellableCoroutine { continuation ->
            center.getPendingNotificationRequestsWithCompletionHandler { requests: List<*>? ->
                continuation.resume(requests.orEmpty().mapNotNull { (it as? UNNotificationRequest)?.identifier })
            }
        }

    override suspend fun add(request: UNNotificationRequest): NSError? =
        suspendCancellableCoroutine { continuation ->
            center.addNotificationRequest(request) { error -> continuation.resume(error) }
        }

    override suspend fun remove(ids: List<String>) {
        center.removePendingNotificationRequestsWithIdentifiers(ids)
    }
}
