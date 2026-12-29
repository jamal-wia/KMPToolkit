package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmClockEngine
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmClockUnavailable
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970

/**
 * [AlarmRinging] over AlarmKit, iOS 26 and later. The system draws the alarm and decides how long it
 * sounds; no code of the app runs when it alerts, only the intents of [AlarmKitOptions].
 *
 * Wire it to the scheduler with [engine]:
 *
 * ```kotlin
 * lateinit var scheduler: AlarmScheduler
 * val ringing: IosAlarmRinging = createAlarmRinging({ scheduler }, presentation)
 * scheduler = createAlarmScheduler(alarmClockEngine = ringing.engine)
 * ```
 *
 * Before iOS 26 nothing rings: the engine answers [AlarmClockUnavailable.UnsupportedOsVersion], so an
 * alarm falls back to a notification or fails, as its `AlarmClockFallback` says.
 *
 * The app needs `NSAlarmKitUsageDescription` in `Info.plist`, and a widget extension for alarms with a
 * snooze or a countdown.
 */
public interface IosAlarmRinging : AlarmRinging {

    /**
     * For `createAlarmScheduler(alarmClockEngine = ...)`. It asks the [RingPresentationResolver] at
     * schedule time. An alarm with a snooze or countdown in an app without a widget extension, and any
     * alarm in an app without the usage description, is [AlarmClockUnavailable.NotConfigured].
     * It never shows the authorization prompt.
     */
    public val engine: AlarmClockEngine

    /** The authorization, now and at every change. */
    public val authorization: Flow<AlarmKitAuthorization>

    /**
     * Asks the user for the AlarmKit authorization; the only call that shows a prompt. Without the usage
     * description, before iOS 26, or once answered, it only returns the state.
     */
    public suspend fun requestAuthorization(): AlarmKitAuthorization

    /**
     * Arms [alarm], replacing an alarm of the same id: the new one is armed first, then the old one is
     * removed, so a refused replacement keeps it. An old alarm that is alerting or snoozed is left as it
     * is; a weekly one is removed whole.
     *
     * This alarm is not known to `AlarmScheduler`: it has no notification fallback, and is removed with
     * [cancel] (or by an `AlarmScheduler` that has [engine], while it waits to alert).
     *
     * @return null on success, otherwise why nothing was armed.
     * @throws IllegalArgumentException for an intent that is not a `LiveActivityIntent`.
     */
    public suspend fun schedule(alarm: AlarmKitAlarm): AlarmClockUnavailable?

    /** Pauses the countdown of [id]. A no-op without one. */
    public suspend fun pause(id: String)

    /** Resumes the paused countdown of [id]. A no-op without one. */
    public suspend fun resume(id: String)

    /** The app's alarms as the system holds them, now and at every change; match them with [alarmKitIdentifier]. */
    public val alarms: Flow<List<AlarmKitAlarmState>>
}

/**
 * Creates the iOS ringing.
 *
 * @param scheduler the scheduler that was given [IosAlarmRinging.engine]; asked for lazily, which breaks
 *   the cycle between the two. Only [AlarmRinging.cancel] uses it.
 * @param presentation texts and look of each alarm the scheduler hands to the engine.
 */
public fun createAlarmRinging(
    scheduler: () -> AlarmScheduler,
    presentation: RingPresentationResolver,
): IosAlarmRinging = AlarmKitRinging(scheduler, presentation, SystemAlarmKit, ::systemEpochMillis)

private fun systemEpochMillis(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()

/** Key of the app's own id in the metadata a widget extension reads. */
internal const val METADATA_ID_KEY: String = "kmptoolkit_alarm_id"

private const val MINIMUM_LEAD_MILLIS: Long = 1_000

/**
 * Serialises every change of AlarmKit alarms across instances. The scheduler's own lock is taken before
 * it (engine calls), so nothing calls the scheduler while holding this one.
 */
private val alarmKitLock: Mutex = Mutex()

internal class AlarmKitRinging(
    private val scheduler: () -> AlarmScheduler,
    private val presentations: RingPresentationResolver,
    private val port: AlarmKitPort,
    private val now: () -> Long,
) : IosAlarmRinging {

    override val engine: AlarmClockEngine = object : AlarmClockEngine {
        override suspend fun schedule(alarm: ScheduledAlarm): AlarmClockUnavailable? {
            unavailability()?.let { return it }
            return arm(
                id = alarm.id,
                schedule = AlarmKitSchedule.Fixed(alarm.fireAtEpochMillis),
                presentation = presentations.presentationFor(alarm),
                metadata = alarm.payload,
            )
        }

        override suspend fun cancel(ids: List<String>) {
            if (!port.isSupported) return
            alarmKitLock.withLock {
                val present: List<PortAlarm> = port.alarms() ?: run {
                    log("the alarms cannot be listed, so $ids were not cancelled")
                    return
                }
                ids.forEach { id -> retire(of(id, present)) }
            }
        }
    }

    override val authorization: Flow<AlarmKitAuthorization> =
        port.authorizationChanges.map { port.authorization() }.distinctUntilChanged()

    override val alarms: Flow<List<AlarmKitAlarmState>> =
        port.alarmChanges.map { listed().map { AlarmKitAlarmState(it.uuid, it.state) } }.distinctUntilChanged()

    override suspend fun requestAuthorization(): AlarmKitAuthorization {
        if (port.isSupported && port.hasUsageDescription &&
            port.authorization() == AlarmKitAuthorization.NotDetermined
        ) {
            port.requestAuthorization()
        }
        return port.authorization()
    }

    override suspend fun schedule(alarm: AlarmKitAlarm): AlarmClockUnavailable? {
        unavailability()?.let { return it }
        return arm(alarm.id, alarm.schedule, alarm.presentation, alarm.metadata)
    }

    override suspend fun stop(id: String) {
        forEachOf(id, { it.state == AlarmKitState.Alerting }) { report("stop", id, port.stop(it.uuid)) }
    }

    override suspend fun snooze(id: String): Boolean {
        var snoozed = false
        forEachOf(id, { it.state == AlarmKitState.Alerting && it.hasPostAlert }) { alarm ->
            val refusal: String? = port.countdown(alarm.uuid)
            report("snooze", id, refusal)
            if (refusal == null) snoozed = true
        }
        return snoozed
    }

    override suspend fun cancel(id: String) {
        withContext(NonCancellable) {
            try {
                // Removes the notification of a fallback too.
                scheduler().cancel(id)
            } finally {
                forEachOf(id, { true }) { alarm ->
                    // An alerting alarm is stopped first so that it falls silent whatever cancel does with it.
                    if (alarm.state == AlarmKitState.Alerting) report("stop", id, port.stop(alarm.uuid))
                    val refusal: String? = port.cancel(alarm.uuid)
                    // Stopping a one-shot alarm removes it, so its cancel is refused.
                    if (alarm.state != AlarmKitState.Alerting) report("cancel", id, refusal)
                }
            }
        }
    }

    override suspend fun pause(id: String) {
        forEachOf(id, { it.state == AlarmKitState.Countdown }) { report("pause", id, port.pause(it.uuid)) }
    }

    override suspend fun resume(id: String) {
        forEachOf(id, { it.state == AlarmKitState.Paused }) { report("resume", id, port.resume(it.uuid)) }
    }

    override fun isRinging(id: String): Flow<Boolean> =
        port.alarmChanges
            .map { of(id, listed()).any { it.state == AlarmKitState.Alerting } }
            .distinctUntilChanged()

    override suspend fun readiness(): Set<RingingProblem> {
        if (!port.isSupported) return setOf(RingingProblem.UnsupportedOsVersion)
        return buildSet {
            if (!port.hasUsageDescription) add(RingingProblem.UsageDescription)
            if (port.authorization() != AlarmKitAuthorization.Authorized) add(RingingProblem.AlarmAuthorization)
            if (!port.hasWidgetExtension) add(RingingProblem.WidgetExtension)
        }
    }

    /** Why no alarm at all can be armed, or null. */
    private fun unavailability(): AlarmClockUnavailable? = when {
        !port.isSupported -> AlarmClockUnavailable.UnsupportedOsVersion
        !port.hasUsageDescription -> AlarmClockUnavailable.NotConfigured
        else -> when (port.authorization()) {
            AlarmKitAuthorization.Authorized -> null
            AlarmKitAuthorization.NotDetermined -> AlarmClockUnavailable.PermissionNotRequested
            AlarmKitAuthorization.Denied -> AlarmClockUnavailable.PermissionDenied
            AlarmKitAuthorization.Unsupported -> AlarmClockUnavailable.UnsupportedOsVersion
        }
    }

    private suspend fun arm(
        id: String,
        schedule: AlarmKitSchedule?,
        presentation: RingPresentation,
        metadata: Map<String, String>,
    ): AlarmClockUnavailable? {
        val request: AlarmKitRequest = requestOf(id, schedule, presentation, metadata)
        val needsWidget: Boolean = request.preAlertSeconds != null || request.postAlertSeconds != null
        // Without the extension the system may drop such an alarm instead of alerting.
        if (needsWidget && !port.hasWidgetExtension) return AlarmClockUnavailable.NotConfigured
        listOfNotNull(request.stopIntent, request.secondary?.intent).forEach { intent ->
            require(port.isLiveActivityIntent(intent)) { "An AlarmKit intent must be a LiveActivityIntent." }
        }
        return alarmKitLock.withLock {
            val before: List<PortAlarm> = port.alarms()
                ?: return@withLock AlarmClockUnavailable.PlatformError("the alarms cannot be listed")
            val free: String = slotsOf(id).firstOrNull { slot -> before.none { it.uuid == slot } }
                ?: return@withLock AlarmClockUnavailable.PlatformError(
                    "no free slot: AlarmKit still holds $ALARM_KIT_SLOTS alarms of this id",
                )
            currentCoroutineContext().ensureActive()
            // Not cancellable: the system may have accepted the alarm when the cancellation arrives, and the
            // answer is what says whether there is something to remove.
            val refusal: AlarmClockUnavailable? = withContext(NonCancellable) { port.schedule(free, request) }
            if (refusal != null) return@withLock refusal
            if (!currentCoroutineContext().isActive) {
                report("cancel", id, port.cancel(free))
                currentCoroutineContext().ensureActive()
            }
            // Read again: an old alarm may have started to alert while the new one was being armed.
            val after: List<PortAlarm> = port.alarms() ?: before
            retire(of(id, after).filter { it.uuid != free })
            null
        }
    }

    /** Removes those that have not fired; an alerting or snoozed one-shot alarm is left as it is. */
    private fun retire(alarms: List<PortAlarm>) {
        alarms.filter { alarm ->
            alarm.repeats ||
                alarm.state == AlarmKitState.Scheduled ||
                // A countdown before the first alert. AlarmKit does not tell it from the snooze of such a timer.
                (alarm.hasPreAlert && alarm.state != AlarmKitState.Alerting)
        }.forEach { report("cancel", it.uuid, port.cancel(it.uuid)) }
    }

    private fun requestOf(
        id: String,
        schedule: AlarmKitSchedule?,
        presentation: RingPresentation,
        metadata: Map<String, String>,
    ): AlarmKitRequest {
        val options: AlarmKitOptions? = presentation.platform as? AlarmKitOptions
        val countdown: AlarmKitCountdown? = options?.countdown
        val custom: AlarmKitCustomButton? = options?.customButton
        val snooze: RingSnooze? = presentation.snooze.takeIf { custom == null }
        val preAlertSeconds: Double? = countdown?.preAlert?.inWholeMilliseconds?.let { it / 1000.0 }
        val counts: Boolean = preAlertSeconds != null || snooze != null
        return AlarmKitRequest(
            schedule = when (schedule) {
                is AlarmKitSchedule.Fixed ->
                    AlarmKitSchedule.Fixed(maxOf(schedule.epochMillis, now() + MINIMUM_LEAD_MILLIS))

                else -> schedule
            },
            title = presentation.title,
            localizedTitle = options?.localizedTitle,
            stopLabel = presentation.stopLabel,
            secondary = when {
                custom != null -> SecondaryButton(custom.label, custom.systemImageName, custom.intent)
                snooze != null -> SecondaryButton(snooze.label, "zzz", null)
                else -> null
            },
            preAlertSeconds = preAlertSeconds,
            postAlertSeconds = snooze?.duration?.inWholeMilliseconds?.let { it / 1000.0 },
            countdownTitle = if (counts) countdown?.title ?: presentation.title else null,
            pause = countdown?.pause.takeIf { counts },
            tintArgb = presentation.tintArgb,
            soundFileName = presentation.soundFileName,
            metadata = metadata + (METADATA_ID_KEY to id),
            stopIntent = options?.stopIntent,
        )
    }

    private suspend fun forEachOf(id: String, matching: (PortAlarm) -> Boolean, action: (PortAlarm) -> Unit) {
        if (!port.isSupported) return
        alarmKitLock.withLock { of(id, listed()).filter(matching).forEach(action) }
    }

    private fun listed(): List<PortAlarm> =
        if (port.isSupported) port.alarms().orEmpty() else emptyList()

    private fun slotsOf(id: String): List<String> = List(ALARM_KIT_SLOTS) { alarmKitIdentifier(id, it) }

    private fun of(id: String, alarms: List<PortAlarm>): List<PortAlarm> {
        val slots: List<String> = slotsOf(id)
        return alarms.filter { it.uuid in slots }
    }

    private fun report(action: String, id: String, refusal: String?) {
        if (refusal != null) log("AlarmKit refused to $action $id: $refusal")
    }

    private fun log(message: String) {
        println("KmpToolkitSchedulerRinging: $message")
    }
}
