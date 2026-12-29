package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmClockUnavailable
import kotlinx.coroutines.flow.Flow

/** What the ringing needs from AlarmKit and the app bundle, so that it can be tested against a fake. */
internal interface AlarmKitPort {
    /** False before iOS 26; then no other member is called, except [authorization]. */
    val isSupported: Boolean

    /** `NSAlarmKitUsageDescription` is present and not blank. */
    val hasUsageDescription: Boolean

    /** The app bundle holds a widget extension. */
    val hasWidgetExtension: Boolean

    fun isLiveActivityIntent(intent: Any): Boolean

    fun authorization(): AlarmKitAuthorization

    /** Shows the prompt while the user has not been asked. */
    suspend fun requestAuthorization()

    /** @return null on success. */
    suspend fun schedule(uuid: String, request: AlarmKitRequest): AlarmClockUnavailable?

    /** These five return a diagnostic when the system refused, null on success. */
    fun stop(uuid: String): String?

    fun countdown(uuid: String): String?

    fun cancel(uuid: String): String?

    fun pause(uuid: String): String?

    fun resume(uuid: String): String?

    /** The app's alarms, or null when the system would not list them. */
    fun alarms(): List<PortAlarm>?

    /** The alarms now and at every change, as [alarms]. */
    val alarmChanges: Flow<List<PortAlarm>?>

    /** The authorization now and at every change. */
    val authorizationChanges: Flow<AlarmKitAuthorization>
}

internal data class PortAlarm(
    val uuid: String,
    val state: AlarmKitState,
    val hasPreAlert: Boolean = false,
    val hasPostAlert: Boolean = false,
    val repeats: Boolean = false,
    /** When a fixed-date alarm first alerts, its pre-alert countdown included; null for any other. */
    val alertEpochMillis: Long? = null,
)

/** One alarm as it is handed to AlarmKit; every decision has been made. */
internal data class AlarmKitRequest(
    val schedule: AlarmKitSchedule?,
    val title: String,
    val localizedTitle: AlarmKitLocalizedText?,
    val stopLabel: String,
    val secondary: SecondaryButton?,
    val preAlertSeconds: Double?,
    val postAlertSeconds: Double?,
    val countdownTitle: String?,
    val pause: AlarmKitPause?,
    val tintArgb: Int?,
    val darkButtonText: Boolean,
    val soundFileName: String?,
    val metadata: Map<String, String>,
    val stopIntent: Any?,
)

/** The second button: a snooze while [intent] is null. */
internal data class SecondaryButton(
    val label: String,
    val systemImageName: String,
    val intent: Any?,
)
