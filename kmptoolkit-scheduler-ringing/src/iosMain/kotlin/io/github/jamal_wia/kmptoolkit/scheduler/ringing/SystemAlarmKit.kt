@file:OptIn(ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmClockUnavailable
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.shim.KMPTAlarmKitBridge
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.shim.KMPTAlarmKitEntry
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.shim.KMPTAlarmKitObservation
import io.github.jamal_wia.kmptoolkit.scheduler.ringing.shim.KMPTAlarmKitSpec
import kotlin.coroutines.resume
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager
import platform.Foundation.NSNumber
import platform.Foundation.numberWithInt

private const val USAGE_DESCRIPTION_KEY: String = "NSAlarmKitUsageDescription"
private const val WIDGET_EXTENSION_POINT: String = "com.apple.widgetkit-extension"

/** The real AlarmKit, through the embedded Swift shim. */
internal object SystemAlarmKit : AlarmKitPort {

    override val isSupported: Boolean
        get() = KMPTAlarmKitBridge.isSupported()

    override val hasUsageDescription: Boolean
        get() = !(NSBundle.mainBundle.objectForInfoDictionaryKey(USAGE_DESCRIPTION_KEY) as? String).isNullOrBlank()

    override val hasWidgetExtension: Boolean
        get() {
            val plugIns: String = NSBundle.mainBundle.builtInPlugInsPath ?: return false
            val names: List<*> = NSFileManager.defaultManager.contentsOfDirectoryAtPath(plugIns, null) ?: return false
            return names.any { name ->
                val extension = NSBundle.bundleWithPath("$plugIns/$name")
                    ?.objectForInfoDictionaryKey("NSExtension") as? Map<*, *>
                extension?.get("NSExtensionPointIdentifier") == WIDGET_EXTENSION_POINT
            }
        }

    override fun isLiveActivityIntent(intent: Any): Boolean = KMPTAlarmKitBridge.isLiveActivityIntent(intent)

    override fun authorization(): AlarmKitAuthorization = when (KMPTAlarmKitBridge.authorizationState()) {
        1L -> AlarmKitAuthorization.NotDetermined
        2L -> AlarmKitAuthorization.Denied
        3L -> AlarmKitAuthorization.Authorized
        else -> AlarmKitAuthorization.Unsupported
    }

    override suspend fun requestAuthorization() {
        suspendCancellableCoroutine { continuation ->
            KMPTAlarmKitBridge.requestAuthorization { continuation.resume(Unit) }
        }
    }

    override suspend fun schedule(uuid: String, request: AlarmKitRequest): AlarmClockUnavailable? =
        suspendCancellableCoroutine { continuation ->
            KMPTAlarmKitBridge.schedule(uuid, specOf(request)) { code: Long, message: String? ->
                continuation.resume(
                    when (code) {
                        0L -> null
                        1L -> AlarmClockUnavailable.LimitReached
                        else -> AlarmClockUnavailable.PlatformError(message)
                    },
                )
            }
        }

    override fun stop(uuid: String): String? = KMPTAlarmKitBridge.stop(uuid)

    override fun countdown(uuid: String): String? = KMPTAlarmKitBridge.countdown(uuid)

    override fun cancel(uuid: String): String? = KMPTAlarmKitBridge.cancel(uuid)

    override fun pause(uuid: String): String? = KMPTAlarmKitBridge.pause(uuid)

    override fun resume(uuid: String): String? = KMPTAlarmKitBridge.resume(uuid)

    override fun alarms(): List<PortAlarm>? = KMPTAlarmKitBridge.alarms()?.map { item ->
        val entry: KMPTAlarmKitEntry = item as KMPTAlarmKitEntry
        PortAlarm(
            uuid = entry.uuid(),
            state = AlarmKitState.entries[entry.state().toInt()],
            hasPreAlert = entry.hasPreAlert(),
            hasPostAlert = entry.hasPostAlert(),
            repeats = entry.repeats(),
        )
    }

    override val alarmChanges: Flow<Unit>
        get() = observing { onChange -> KMPTAlarmKitBridge.observeAlarms(onChange) }

    override val authorizationChanges: Flow<Unit>
        get() = observing { onChange -> KMPTAlarmKitBridge.observeAuthorization(onChange) }

    /** A signal per change; the collector reads the current value, so signals may be conflated. */
    private fun observing(observe: (() -> Unit) -> KMPTAlarmKitObservation): Flow<Unit> = callbackFlow {
        val observation: KMPTAlarmKitObservation = observe { trySend(Unit) }
        trySend(Unit)
        awaitClose { observation.cancel() }
    }.conflate()
}

/** The Objective-C form of a request. */
internal fun specOf(request: AlarmKitRequest): KMPTAlarmKitSpec {
    val spec = KMPTAlarmKitSpec()
    when (val schedule: AlarmKitSchedule? = request.schedule) {
        null -> spec.setScheduleKind(0)
        is AlarmKitSchedule.Fixed -> {
            spec.setScheduleKind(1)
            spec.setFireAtEpochSeconds(schedule.epochMillis / 1000.0)
        }

        is AlarmKitSchedule.Daytime -> {
            spec.setScheduleKind(2)
            spec.setHour(schedule.hour.toLong())
            spec.setMinute(schedule.minute.toLong())
            spec.setWeekdays(schedule.weekdays.sorted().map { NSNumber.numberWithInt(it.ordinal + 1) })
        }
    }
    spec.setTitle(request.title)
    spec.setTitleKey(request.localizedTitle?.key)
    spec.setTitleTable(request.localizedTitle?.table)
    spec.setStopLabel(request.stopLabel)
    request.secondary?.let { button ->
        spec.setSecondaryLabel(button.label)
        spec.setSecondarySymbol(button.systemImageName)
        spec.setCustomIntent(button.intent)
    }
    spec.setPreAlertSeconds(request.preAlertSeconds ?: 0.0)
    spec.setPostAlertSeconds(request.postAlertSeconds ?: 0.0)
    spec.setCountdownTitle(request.countdownTitle)
    spec.setPauseLabel(request.pause?.pauseLabel)
    spec.setPausedTitle(request.pause?.pausedTitle)
    spec.setResumeLabel(request.pause?.resumeLabel)
    spec.setHasTint(request.tintArgb != null)
    spec.setTintArgb(request.tintArgb?.toLong() ?: 0L)
    spec.setSoundFileName(request.soundFileName)
    spec.setMetadata(request.metadata.entries.associate { (key, value) -> key as Any? to value })
    spec.setStopIntent(request.stopIntent)
    return spec
}
