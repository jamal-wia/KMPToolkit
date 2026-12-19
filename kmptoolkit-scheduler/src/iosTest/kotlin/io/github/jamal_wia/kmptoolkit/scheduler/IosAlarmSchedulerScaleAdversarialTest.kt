package io.github.jamal_wia.kmptoolkit.scheduler

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSError
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNTimeIntervalNotificationTrigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Boundaries of the iOS scheduler against a fake notification center: foreign pending requests under the
 * documented cap of 64, cancelAll as one center call, a huge id and payload, and the extremes of the fire time.
 */
class IosAlarmSchedulerScaleAdversarialTest {

    private class Center(foreign: List<String> = emptyList()) : NotificationCenterPort {
        val pending: LinkedHashMap<String, UNNotificationRequest> = LinkedHashMap()
        val foreignIds: List<String> = foreign
        var removeCalls: Int = 0

        init {
            foreign.forEach { pending[it] = UNNotificationRequest.requestWithIdentifier(it, platform.UserNotifications.UNMutableNotificationContent(), null) }
        }

        override suspend fun isAuthorizationDenied(): Boolean = false
        override suspend fun pendingIdentifiers(): List<String> = pending.keys.toList()
        override suspend fun add(request: UNNotificationRequest): NSError? {
            pending[request.identifier] = request
            return null
        }

        override suspend fun remove(ids: List<String>) {
            removeCalls++
            ids.forEach { pending.remove(it) }
        }
    }

    private fun alarm(id: String, at: Long = 10_000_000_000_000L, payload: Map<String, String> = emptyMap()): ScheduledAlarm =
        ScheduledAlarm(id, "T", at, AlarmNotification("t", "b", "c"), payload)

    private fun scheduler(center: NotificationCenterPort): IosAlarmScheduler =
        IosAlarmScheduler(AlarmSoundResolver { null }, AlarmSchedulerConfig(), center)

    @Test
    fun foreignPendingRequestsCountTowardTheCapAsDocumented() = runBlocking<Unit> {
        val center = Center(foreign = (0 until 20).map { "foreign-$it" })
        val scheduler: IosAlarmScheduler = scheduler(center)
        val results: List<AlarmScheduleResult> = (0 until 100).map { scheduler.schedule(alarm("ours-$it")) }
        assertEquals(PENDING_REQUEST_CAP - 20, results.count { it == AlarmScheduleResult.Exact })
        assertEquals(PENDING_REQUEST_CAP, center.pending.size)
        // An id of ours that equals a foreign id replaces it and is not counted twice: documented as the same identifier.
        assertEquals(AlarmScheduleResult.Exact, scheduler.schedule(alarm("foreign-3")))
        assertEquals(PENDING_REQUEST_CAP, center.pending.size)
    }

    @Test
    fun cancelAllOfIdsWithDuplicatesIsOneCenterCallAndAnEmptyCollectionNone() = runBlocking<Unit> {
        withTimeout(60_000) {
            val center = Center()
            val scheduler: IosAlarmScheduler = scheduler(center)
            (0 until 40).forEach { scheduler.schedule(alarm("keep-$it")) }
            val ids: List<String> = listOf("gone-0", "gone-0", "keep-0", "keep-0")
            val before: Int = center.removeCalls
            scheduler.cancelAll(ids)
            assertEquals(before + 1, center.removeCalls, "one call to the center for the whole collection")
            assertEquals(39, center.pending.size)
            val calls: Int = center.removeCalls
            scheduler.cancelAll(emptyList())
            assertEquals(calls, center.removeCalls, "an empty collection must not reach the center")
        }
    }

    @Test
    fun aHugeIdAndAHugePayloadReachTheRequestIntact() = runBlocking<Unit> {
        val center = Center()
        val scheduler: IosAlarmScheduler = scheduler(center)
        val id: String = "x".repeat(100_000)
        val payload: Map<String, String> = (0 until 20_000).associate { "k$it" to "v$it" }
        assertEquals(AlarmScheduleResult.Exact, scheduler.schedule(alarm(id, payload = payload)))
        val request: UNNotificationRequest = center.pending.getValue(id)
        assertEquals(id, request.identifier)
        assertEquals(20_000 + 2, request.content.userInfo.size, "the payload plus the alarm's own id and type")
        assertEquals("v19999", request.content.userInfo["k19999"])
        assertEquals(id, request.content.userInfo[AlarmSchedulerConfig.DEFAULT_ALARM_ID_KEY])
        scheduler.cancel(id)
        assertEquals(0, center.pending.size)
    }

    @Test
    fun fireTimesAtTheExtremesOfLongGiveAValidTriggerAndNeverThrow() = runBlocking<Unit> {
        val center = Center()
        val scheduler: IosAlarmScheduler = scheduler(center)
        val times: List<Long> = listOf(Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE)
        times.forEachIndexed { index, at ->
            assertEquals(AlarmScheduleResult.Exact, scheduler.schedule(alarm("extreme-$index", at = at)), "fire time $at")
            val trigger = center.pending.getValue("extreme-$index").trigger as UNTimeIntervalNotificationTrigger
            assertTrue(trigger.timeInterval >= 1.0 && trigger.timeInterval.isFinite(), "fire time $at gave ${trigger.timeInterval}")
            assertEquals(false, trigger.repeats)
        }
    }
}
