package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.AlarmClockUnavailable
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduleResult
import io.github.jamal_wia.kmptoolkit.scheduler.AlarmScheduler
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update

/** AlarmKit as the ringing sees it: a set of alarms by UUID that changes state like the system's. */
internal class FakeAlarmKit : AlarmKitPort {
    override var isSupported: Boolean = true
    override var hasUsageDescription: Boolean = true
    override var hasWidgetExtension: Boolean = true

    private val authorizationVersion: MutableStateFlow<Int> = MutableStateFlow(0)
    private val alarmVersion: MutableStateFlow<Int> = MutableStateFlow(0)

    var state: AlarmKitAuthorization = AlarmKitAuthorization.Authorized
        set(value) {
            field = value
            authorizationVersion.update { it + 1 }
        }

    var answer: AlarmKitAuthorization = AlarmKitAuthorization.Authorized
    var prompts: Int = 0
    var observers: Int = 0
    var listable: Boolean = true
    var limit: Int = Int.MAX_VALUE
    var scheduleRefusal: AlarmClockUnavailable? = null
    var cancelRefused: Boolean = false
    var gate: CompletableDeferred<Unit>? = null
    val entered: CompletableDeferred<Unit> = CompletableDeferred()

    val held: LinkedHashMap<String, PortAlarm> = LinkedHashMap()
    val requests: LinkedHashMap<String, AlarmKitRequest> = LinkedHashMap()
    val calls: MutableList<String> = mutableListOf()

    fun set(uuid: String, state: AlarmKitState) {
        held[uuid] = held.getValue(uuid).copy(state = state)
        changed()
    }

    private fun changed() {
        alarmVersion.update { it + 1 }
    }

    override fun isLiveActivityIntent(intent: Any): Boolean = intent is FakeIntent

    override fun authorization(): AlarmKitAuthorization =
        if (isSupported) state else AlarmKitAuthorization.Unsupported

    /** The scheduler's pending notifications, by id. */
    val notifications: MutableSet<String> = mutableSetOf()

    suspend fun replacingNotification(
        id: String,
        arm: suspend () -> AlarmClockUnavailable?,
    ): AlarmClockUnavailable? = arm().also { refusal -> if (refusal == null) notifications.remove(id) }

    override suspend fun requestAuthorization() {
        prompts++
        state = answer
    }

    override suspend fun schedule(uuid: String, request: AlarmKitRequest): AlarmClockUnavailable? {
        calls += "schedule $uuid"
        entered.complete(Unit)
        gate?.await()
        scheduleRefusal?.let { return it }
        check(uuid !in held) { "a slot in use was scheduled again" }
        if (held.size >= limit) return AlarmClockUnavailable.LimitReached
        held[uuid] = PortAlarm(
            uuid = uuid,
            state = AlarmKitState.Scheduled,
            hasPreAlert = request.preAlertSeconds != null,
            hasPostAlert = request.postAlertSeconds != null,
            repeats = (request.schedule as? AlarmKitSchedule.Daytime)?.weekdays?.isNotEmpty() == true,
            alertEpochMillis = (request.schedule as? AlarmKitSchedule.Fixed)
                ?.let { it.epochMillis + ((request.preAlertSeconds ?: 0.0) * 1000).toLong() },
        )
        requests[uuid] = request
        changed()
        return null
    }

    override fun stop(uuid: String): String? = act("stop", uuid) { alarm ->
        if (alarm.repeats) held[uuid] = alarm.copy(state = AlarmKitState.Scheduled) else held.remove(uuid)
    }

    override fun countdown(uuid: String): String? =
        act("countdown", uuid) { held[uuid] = it.copy(state = AlarmKitState.Countdown) }

    override fun cancel(uuid: String): String? =
        if (cancelRefused) "refused" else act("cancel", uuid) { held.remove(uuid) }

    override fun pause(uuid: String): String? = act("pause", uuid) { held[uuid] = it.copy(state = AlarmKitState.Paused) }

    override fun resume(uuid: String): String? =
        act("resume", uuid) { held[uuid] = it.copy(state = AlarmKitState.Countdown) }

    private fun act(name: String, uuid: String, action: (PortAlarm) -> Unit): String? {
        calls += "$name $uuid"
        val alarm: PortAlarm = held[uuid] ?: return "no such alarm"
        action(alarm)
        changed()
        return null
    }

    override fun alarms(): List<PortAlarm>? = if (listable) held.values.toList() else null

    override val alarmChanges: Flow<List<PortAlarm>?> = alarmVersion.observed { alarms() }

    override val authorizationChanges: Flow<AlarmKitAuthorization> =
        authorizationVersion.observed { authorization() }

    private fun <T> Flow<Int>.observed(read: () -> T): Flow<T> =
        map { read() }.onStart { observers++ }.onCompletion { observers-- }
}

internal object FakeIntent

internal class FakeScheduler(private val onCancel: suspend (String) -> Unit = {}) : AlarmScheduler {
    val cancelled: MutableList<String> = mutableListOf()

    override suspend fun schedule(alarm: ScheduledAlarm): AlarmScheduleResult =
        error("the ringing never schedules through the scheduler on iOS")

    override suspend fun cancel(id: String) {
        cancelled += id
        onCancel(id)
    }

    override suspend fun cancelAll(ids: Collection<String>) {
        ids.forEach { cancel(it) }
    }
}
