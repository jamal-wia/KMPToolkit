package io.github.jamal_wia.kmptoolkit.scheduler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import platform.Foundation.NSError
import platform.UserNotifications.UNNotificationRequest

/**
 * The iOS seam: `AlarmDelivery.AlarmClock` goes to the `AlarmClockEngine`, falls back or fails as the
 * alarm asks, and one id is one alarm across the notification center and the engine.
 */
class IosAlarmClockEngineTest {

    private class FakeCenter(var denied: Boolean = false) : NotificationCenterPort {
        val pending: LinkedHashSet<String> = linkedSetOf()
        var addCalls: Int = 0
        var addError: NSError? = null

        override suspend fun isAuthorizationDenied(): Boolean = denied
        override suspend fun pendingIdentifiers(): List<String> = pending.toList()

        override suspend fun add(request: UNNotificationRequest): NSError? {
            addCalls++
            if (addError == null) pending += request.identifier
            return addError
        }

        override suspend fun remove(ids: List<String>) {
            pending.removeAll(ids.toSet())
        }
    }

    /** Arms after [gate] opens, so that a cancellation or a second call can arrive in the middle. */
    private class FakeEngine(var refusal: AlarmClockUnavailable? = null) : AlarmClockEngine {
        val armed: LinkedHashMap<String, ScheduledAlarm> = LinkedHashMap()
        val entered: CompletableDeferred<Unit> = CompletableDeferred()
        var gate: CompletableDeferred<Unit>? = null
        var cancelGate: CompletableDeferred<Unit>? = null
        val cancelEntered: CompletableDeferred<Unit> = CompletableDeferred()
        var cancelFailure: Exception? = null

        override suspend fun schedule(alarm: ScheduledAlarm): AlarmClockUnavailable? {
            entered.complete(Unit)
            gate?.await()
            refusal?.let { return it }
            armed[alarm.id] = alarm
            return null
        }

        override suspend fun cancel(ids: List<String>) {
            cancelEntered.complete(Unit)
            cancelGate?.await()
            cancelFailure?.let { throw it }
            ids.forEach { armed.remove(it) }
        }
    }

    private val reasons: List<AlarmClockUnavailable> = listOf(
        AlarmClockUnavailable.UnsupportedOsVersion,
        AlarmClockUnavailable.NotConfigured,
        AlarmClockUnavailable.PermissionNotRequested,
        AlarmClockUnavailable.PermissionDenied,
        AlarmClockUnavailable.LimitReached,
        AlarmClockUnavailable.PlatformError("m"),
    )

    private val orStandard: AlarmDelivery = AlarmDelivery.AlarmClock(AlarmClockFallback.Standard)
    private val orFail: AlarmDelivery = AlarmDelivery.AlarmClock(AlarmClockFallback.Fail)

    private fun alarm(delivery: AlarmDelivery, id: String = "a"): ScheduledAlarm = ScheduledAlarm(
        id = id,
        type = "T",
        fireAtEpochMillis = 10_000_000_000_000L,
        notification = AlarmNotification("t", "b", "c"),
        delivery = delivery,
    )

    private fun scheduler(center: FakeCenter, engine: AlarmClockEngine?): AlarmScheduler =
        IosAlarmScheduler(AlarmSoundResolver { null }, AlarmSchedulerConfig(), center, engine)

    private fun test(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) {
        runBlocking { withTimeout(20_000L) { block() } }
    }

    @Test
    fun `an alarm clock goes to the engine and not to the notification center`() = test {
        val center = FakeCenter()
        val engine = FakeEngine()

        val result: AlarmScheduleResult = scheduler(center, engine).schedule(alarm(orStandard))

        assertEquals(AlarmScheduleResult.AlarmClock, result)
        assertEquals(listOf("a"), engine.armed.keys.toList())
        assertEquals(0, center.addCalls)
    }

    @Test
    fun `denied notifications and a full pending list do not block an alarm clock`() = test {
        val center = FakeCenter(denied = true)
        repeat(PENDING_REQUEST_CAP) { center.pending += "other-$it" }

        val result: AlarmScheduleResult = scheduler(center, FakeEngine()).schedule(alarm(orFail))

        assertEquals(AlarmScheduleResult.AlarmClock, result)
    }

    @Test
    fun `every reason falls back to a notification and removes the earlier alarm clock`() = test {
        for (reason: AlarmClockUnavailable in reasons) {
            val center = FakeCenter()
            val engine = FakeEngine()
            val scheduler: AlarmScheduler = scheduler(center, engine)
            scheduler.schedule(alarm(orStandard))
            engine.refusal = reason

            val result: AlarmScheduleResult = scheduler.schedule(alarm(orStandard))

            assertEquals(AlarmScheduleResult.FellBack(reason, AlarmScheduleResult.Exact), result)
            assertEquals(setOf("a"), center.pending, "$reason")
            assertEquals(emptySet(), engine.armed.keys, "$reason: the id must not be armed twice")
        }
    }

    @Test
    fun `every reason with Fail changes nothing`() = test {
        for (reason: AlarmClockUnavailable in reasons) {
            val center = FakeCenter()
            val engine = FakeEngine()
            val scheduler: AlarmScheduler = scheduler(center, engine)
            scheduler.schedule(alarm(AlarmDelivery.Standard))
            engine.refusal = reason

            val result: AlarmScheduleResult = scheduler.schedule(alarm(orFail))

            assertEquals(AlarmScheduleResult.Failed(AlarmFailure.AlarmClockNotAvailable(reason)), result)
            assertEquals(setOf("a"), center.pending, "$reason: the earlier alarm stays")
            assertEquals(1, center.addCalls, "$reason: nothing was added for the refused call")
        }
    }

    @Test
    fun `a failing fallback answers its own reason and keeps the earlier alarm clock`() = test {
        val center = FakeCenter()
        val engine = FakeEngine()
        val scheduler: AlarmScheduler = scheduler(center, engine)
        scheduler.schedule(alarm(orStandard))
        engine.refusal = AlarmClockUnavailable.LimitReached
        center.denied = true

        val result: AlarmScheduleResult = scheduler.schedule(alarm(orStandard))

        assertEquals(AlarmScheduleResult.Failed(AlarmFailure.NotificationPermissionDenied), result)
        assertEquals(setOf("a"), engine.armed.keys)
        assertTrue(center.pending.isEmpty())
    }

    @Test
    fun `without an engine an alarm clock is not configured`() = test {
        val center = FakeCenter()
        val scheduler: AlarmScheduler = scheduler(center, engine = null)

        assertEquals(
            AlarmScheduleResult.FellBack(AlarmClockUnavailable.NotConfigured, AlarmScheduleResult.Exact),
            scheduler.schedule(alarm(orStandard, id = "s")),
        )
        assertEquals(
            AlarmScheduleResult.Failed(AlarmFailure.AlarmClockNotAvailable(AlarmClockUnavailable.NotConfigured)),
            scheduler.schedule(alarm(orFail, id = "f")),
        )
        assertEquals(setOf("s"), center.pending)
    }

    @Test
    fun `one id is never armed twice when the delivery changes`() = test {
        val center = FakeCenter()
        val engine = FakeEngine()
        val scheduler: AlarmScheduler = scheduler(center, engine)

        scheduler.schedule(alarm(AlarmDelivery.Standard))
        scheduler.schedule(alarm(orStandard))
        assertEquals(emptySet(), center.pending)
        assertEquals(setOf("a"), engine.armed.keys)

        scheduler.schedule(alarm(AlarmDelivery.Standard))
        assertEquals(setOf("a"), center.pending)
        assertEquals(emptySet(), engine.armed.keys)
    }

    @Test
    fun `a standard alarm that fails keeps the earlier alarm clock`() = test {
        val center = FakeCenter()
        val engine = FakeEngine()
        val scheduler: AlarmScheduler = scheduler(center, engine)
        scheduler.schedule(alarm(orStandard))
        center.denied = true

        scheduler.schedule(alarm(AlarmDelivery.Standard))

        assertEquals(setOf("a"), engine.armed.keys)
    }

    @Test
    fun `cancel and cancelAll clear both kinds`() = test {
        val center = FakeCenter()
        val engine = FakeEngine()
        val scheduler: AlarmScheduler = scheduler(center, engine)
        scheduler.schedule(alarm(orStandard, id = "clock"))
        scheduler.schedule(alarm(AlarmDelivery.Standard, id = "plain"))

        scheduler.cancel("clock")
        assertEquals(emptySet(), engine.armed.keys)
        assertEquals(setOf("plain"), center.pending)

        scheduler.schedule(alarm(orStandard, id = "clock"))
        scheduler.cancelAll(listOf("clock", "plain", "ghost"))
        assertEquals(emptySet(), engine.armed.keys)
        assertEquals(emptySet(), center.pending)
    }

    @Test
    fun `a schedule cancelled inside the engine arms nothing keeps the earlier alarm and frees the lock`() = test {
        val center = FakeCenter()
        val engine = FakeEngine()
        val scheduler: AlarmScheduler = scheduler(center, engine)
        scheduler.schedule(alarm(AlarmDelivery.Standard))
        engine.gate = CompletableDeferred()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { scheduler.schedule(alarm(orStandard)) }
        engine.entered.await()

        job.cancelAndJoin()

        assertEquals(emptySet(), engine.armed.keys)
        assertEquals(setOf("a"), center.pending)
        engine.gate = null
        assertEquals(AlarmScheduleResult.AlarmClock, scheduler.schedule(alarm(orStandard)))
    }

    @Test
    fun `a cancel issued while the engine is arming waits and then removes the alarm`() = test {
        val engine = FakeEngine().also { it.gate = CompletableDeferred() }
        val scheduler: AlarmScheduler = scheduler(FakeCenter(), engine)
        val scheduling = async { scheduler.schedule(alarm(orStandard)) }
        engine.entered.await()
        val cancelling = async(start = CoroutineStart.UNDISPATCHED) { scheduler.cancel("a") }
        yield()
        assertTrue(!cancelling.isCompleted, "cancel must wait for the schedule in flight")

        engine.gate?.complete(Unit)

        assertEquals(AlarmScheduleResult.AlarmClock, scheduling.await())
        cancelling.await()
        assertEquals(emptySet(), engine.armed.keys)
    }

    @Test
    fun `an engine that throws propagates and leaves the scheduler usable`() = test {
        val center = FakeCenter()
        val throwing: AlarmClockEngine = object : AlarmClockEngine {
            override suspend fun schedule(alarm: ScheduledAlarm): AlarmClockUnavailable? =
                throw IllegalStateException("engine")

            override suspend fun cancel(ids: List<String>) = Unit
        }
        val scheduler: AlarmScheduler = scheduler(center, throwing)

        assertFailsWith<IllegalStateException> { scheduler.schedule(alarm(orStandard)) }

        assertEquals(AlarmScheduleResult.Exact, scheduler.schedule(alarm(AlarmDelivery.Standard)))
    }

    @Test
    fun `an engine whose cancel throws does not fail a schedule that armed nor a cancel`() = test {
        val center = FakeCenter()
        val engine = FakeEngine().also { it.cancelFailure = IllegalStateException("cancel") }
        val scheduler: AlarmScheduler = scheduler(center, engine)
        scheduler.schedule(alarm(orStandard))

        assertEquals(AlarmScheduleResult.Exact, scheduler.schedule(alarm(AlarmDelivery.Standard)))
        engine.refusal = AlarmClockUnavailable.LimitReached
        assertEquals(
            AlarmScheduleResult.FellBack(AlarmClockUnavailable.LimitReached, AlarmScheduleResult.Exact),
            scheduler.schedule(alarm(orStandard)),
        )
        assertEquals(setOf("a"), center.pending)

        scheduler.cancel("a")
        assertEquals(emptySet(), center.pending)
        scheduler.schedule(alarm(AlarmDelivery.Standard))
        scheduler.cancelAll(listOf("a"))
        assertEquals(emptySet(), center.pending)

        engine.cancelFailure = null
        scheduler.cancel("a")
        assertEquals(emptySet(), engine.armed.keys, "a later cancel asks the engine again")
    }

    @Test
    fun `a schedule cancelled while the engine alarm is removed keeps only the new notification`() = test {
        val center = FakeCenter()
        val engine = FakeEngine()
        val scheduler: AlarmScheduler = scheduler(center, engine)
        scheduler.schedule(alarm(orStandard))
        engine.cancelGate = CompletableDeferred()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { scheduler.schedule(alarm(AlarmDelivery.Standard)) }
        engine.cancelEntered.await()

        job.cancel()
        yield()
        assertTrue(!job.isCompleted, "the removal is not cancellable")
        engine.cancelGate?.complete(Unit)
        job.join()

        assertEquals(emptySet(), engine.armed.keys)
        assertEquals(setOf("a"), center.pending)
    }

    @Test
    fun `a cancel cancelled while the engine is removing still removes both kinds`() = test {
        val center = FakeCenter()
        val engine = FakeEngine()
        val scheduler: AlarmScheduler = scheduler(center, engine)
        scheduler.schedule(alarm(orStandard, id = "clock"))
        scheduler.schedule(alarm(AlarmDelivery.Standard, id = "plain"))
        engine.cancelGate = CompletableDeferred()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { scheduler.cancelAll(listOf("clock", "plain")) }
        engine.cancelEntered.await()

        job.cancel()
        yield()
        assertTrue(!job.isCompleted, "the removal is not cancellable")
        engine.cancelGate?.complete(Unit)
        job.join()

        assertEquals(emptySet(), engine.armed.keys)
        assertEquals(emptySet(), center.pending)
    }

    @Test
    fun `a fallback the center refuses keeps the earlier alarm clock`() = test {
        for (full: Boolean in listOf(false, true)) {
            val center = FakeCenter()
            val engine = FakeEngine()
            val scheduler: AlarmScheduler = scheduler(center, engine)
            scheduler.schedule(alarm(orStandard))
            engine.refusal = AlarmClockUnavailable.LimitReached
            if (full) {
                repeat(PENDING_REQUEST_CAP) { center.pending += "other-$it" }
            } else {
                center.addError = NSError.errorWithDomain("test", 1, null)
            }

            val result: AlarmScheduleResult = scheduler.schedule(alarm(orStandard))

            assertTrue(
                result is AlarmScheduleResult.Failed && result.reason is AlarmFailure.PlatformError,
                "full=$full: $result",
            )
            assertEquals(setOf("a"), engine.armed.keys, "full=$full")
            assertTrue("a" !in center.pending, "full=$full")
        }
    }

    @Test
    fun theHookRemovesThePendingNotificationOnlyWhenTheAlarmWasArmed(): Unit = runBlocking {
        val center = FakeCenter()
        center.pending += listOf("a", "b")

        replacePendingNotification("a", center) { AlarmClockUnavailable.LimitReached }
        assertFailsWith<IllegalStateException> { replacePendingNotification("a", center) { error("boom") } }
        assertEquals(listOf("a", "b"), center.pending.toList())

        replacePendingNotification("a", center) { null }
        assertEquals(listOf("b"), center.pending.toList())
    }
}
