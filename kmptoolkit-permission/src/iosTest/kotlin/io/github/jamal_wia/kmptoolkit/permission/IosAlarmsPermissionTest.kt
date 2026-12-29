@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.permission

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import platform.UIKit.UIApplicationOpenSettingsURLString

/** [IosPermission.Alarms]: the answers come from the app's [IosAlarmAuthorization], never from a platform call. */
class IosAlarmsPermissionTest {

    private class ScriptedAlarms(
        var state: IosAlarmAuthorizationStatus = IosAlarmAuthorizationStatus.NotDetermined,
    ) : IosAlarmAuthorization {
        var reads: Int = 0
        var requests: Int = 0
        var answer: IosAlarmAuthorizationStatus = IosAlarmAuthorizationStatus.Authorized
        var readFailure: Exception? = null
        var requestFailure: Exception? = null
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun status(): IosAlarmAuthorizationStatus {
            reads++
            readFailure?.let { throw it }
            return state
        }

        override suspend fun request(): IosAlarmAuthorizationStatus {
            requests++
            gate?.await()
            requestFailure?.let { throw it }
            state = answer
            return state
        }
    }

    private val logger = ListLogger()

    private fun controller(
        alarms: IosAlarmAuthorization?,
        hasKey: Boolean = true,
        hasAlarmKit: Boolean = true,
        port: FakeIosAuthorizationPort = FakeIosAuthorizationPort(),
    ): PermissionController = IosPermissionController(
        logger,
        IosPermissionOptions(alarmAuthorization = alarms),
        { hasKey },
        port,
        hasAlarmKit,
    )

    private fun TestScope.collecting(controller: PermissionController): Pair<Job, List<PermissionStatus>> {
        val seen: MutableList<PermissionStatus> = mutableListOf()
        val job: Job = launch { controller.observe(IosPermission.Alarms).collect { seen += it } }
        runCurrent()
        return job to seen
    }

    @Test
    fun `each authorization state reads as its status`() = runTest {
        mapOf(
            IosAlarmAuthorizationStatus.NotDetermined to PermissionStatus.NotDetermined,
            IosAlarmAuthorizationStatus.Denied to PermissionStatus.PermanentlyDenied,
            IosAlarmAuthorizationStatus.Authorized to PermissionStatus.Granted,
        ).forEach { (state, expected) ->
            assertEquals(expected, controller(ScriptedAlarms(state)).check(IosPermission.Alarms), "$state")
        }
    }

    @Test
    fun `a request asks once while undetermined and returns the answer`() = runTest {
        val alarms = ScriptedAlarms().apply { answer = IosAlarmAuthorizationStatus.Denied }
        val controller: PermissionController = controller(alarms)

        assertEquals(PermissionStatus.PermanentlyDenied, controller.request(IosPermission.Alarms))
        assertEquals(PermissionStatus.PermanentlyDenied, controller.request(IosPermission.Alarms))
        assertEquals(1, alarms.requests)
    }

    @Test
    fun `a request from a decided state does not ask`() = runTest {
        listOf(IosAlarmAuthorizationStatus.Denied, IosAlarmAuthorizationStatus.Authorized).forEach { state ->
            val alarms = ScriptedAlarms(state)

            controller(alarms).request(IosPermission.Alarms)

            assertEquals(0, alarms.requests, "$state")
        }
    }

    @Test
    fun `without an authorization the entry is unavailable and says so once`() = runTest {
        val controller: PermissionController = controller(alarms = null)

        assertEquals(PermissionStatus.Unavailable, controller.check(IosPermission.Alarms))
        assertEquals(PermissionStatus.Unavailable, controller.request(IosPermission.Alarms))
        assertEquals(1, logger.messages.size, "${logger.messages}")
    }

    @Test
    fun `without the purpose string the app is never called`() = runTest {
        val alarms = ScriptedAlarms()
        val controller: PermissionController = controller(alarms, hasKey = false)

        assertEquals(PermissionStatus.Unavailable, controller.check(IosPermission.Alarms))
        assertEquals(PermissionStatus.Unavailable, controller.request(IosPermission.Alarms))
        assertEquals(0, alarms.reads + alarms.requests)
    }

    @Test
    fun `below iOS 26 the entry is unavailable and neither the app nor the purpose string is touched`() = runTest {
        val alarms = ScriptedAlarms()
        val controller: PermissionController = controller(alarms, hasKey = false, hasAlarmKit = false)

        assertEquals(PermissionStatus.Unavailable, controller.check(IosPermission.Alarms))
        assertEquals(PermissionStatus.Unavailable, controller.request(IosPermission.Alarms))
        assertEquals(0, alarms.reads + alarms.requests)
        assertEquals(emptyList(), logger.messages)
    }

    @Test
    fun `a read that throws reads unavailable and is logged once`() = runTest {
        val alarms = ScriptedAlarms().apply { readFailure = IllegalStateException("broken") }
        val controller: PermissionController = controller(alarms)

        assertEquals(PermissionStatus.Unavailable, controller.check(IosPermission.Alarms))
        assertEquals(PermissionStatus.Unavailable, controller.request(IosPermission.Alarms))
        assertEquals(0, alarms.requests)
        assertEquals(1, logger.messages.size, "${logger.messages}")
    }

    @Test
    fun `a request that throws is logged and answers what the authorization reads`() = runTest {
        val alarms = ScriptedAlarms().apply { requestFailure = IllegalStateException("broken") }

        assertEquals(PermissionStatus.NotDetermined, controller(alarms).request(IosPermission.Alarms))
        assertEquals(1, logger.messages.size, "${logger.messages}")
    }

    @Test
    fun `a cancelled request is not swallowed and frees the next one`() = runTest {
        val alarms = ScriptedAlarms().apply { gate = CompletableDeferred() }
        val controller: PermissionController = controller(alarms)
        var answered: PermissionStatus? = null
        val job: Job = launch { answered = controller.request(IosPermission.Alarms) }
        runCurrent()

        job.cancel()
        runCurrent()
        alarms.gate = null

        assertEquals(null, answered)
        assertEquals(PermissionStatus.Granted, controller.request(IosPermission.Alarms))
        assertEquals(emptyList(), logger.messages)
    }

    @Test
    fun `a CancellationException of the app's own read is a failure and the observer keeps emitting`() = runTest {
        val alarms = ScriptedAlarms(IosAlarmAuthorizationStatus.Authorized)
        val port = FakeIosAuthorizationPort()
        val controller: PermissionController = controller(alarms, port = port)
        val (job, seen) = collecting(controller)

        alarms.readFailure = CancellationException("the adapter's own")
        assertEquals(PermissionStatus.Unavailable, controller.check(IosPermission.Alarms))
        assertEquals(PermissionStatus.Unavailable, controller.request(IosPermission.Alarms))
        port.activate()
        runCurrent()
        alarms.readFailure = null
        port.activate()
        runCurrent()

        assertEquals(true, job.isActive)
        assertEquals(
            listOf(PermissionStatus.Granted, PermissionStatus.Unavailable, PermissionStatus.Granted),
            seen,
        )
        job.cancel()
    }

    @Test
    fun `a CancellationException of the app's own request is logged and answers what the authorization reads`() =
        runTest {
            val alarms = ScriptedAlarms().apply { requestFailure = CancellationException("the adapter's own") }

            assertEquals(PermissionStatus.NotDetermined, controller(alarms).request(IosPermission.Alarms))
            assertEquals(1, logger.messages.size, "${logger.messages}")
        }

    @Test
    fun `an empty or blank alarm purpose string counts as missing`() {
        val key = "NSAlarmKitUsageDescription"

        assertEquals(false, declaresPurpose(key, null))
        assertEquals(false, declaresPurpose(key, ""))
        assertEquals(false, declaresPurpose(key, "   "))
        assertEquals(true, declaresPurpose(key, "Wakes you up"))
    }

    @Test
    fun `a flow asks once and ends granted`() = runTest {
        val alarms = ScriptedAlarms()
        val flow = PermissionRequestFlow(IosPermission.Alarms, controller(alarms))

        assertEquals(PermissionFlowState.Granted, flow.start())
        assertEquals(1, alarms.requests)
    }

    @Test
    fun `a refused flow offers Settings and does not ask again`() = runTest {
        val alarms = ScriptedAlarms().apply { answer = IosAlarmAuthorizationStatus.Denied }
        val flow = PermissionRequestFlow(IosPermission.Alarms, controller(alarms))
        val settings = PermissionFlowState.AwaitingExplanation(
            ExplanationMoment.SettingsOnly,
            ExplanationNext.AppSettings,
        )

        assertEquals(settings, flow.start())
        assertEquals(settings, flow.start())
        assertEquals(1, alarms.requests)
    }

    @Test
    fun `below iOS 26 a flow ends as unavailable`() = runTest {
        val alarms = ScriptedAlarms()
        val flow = PermissionRequestFlow(IosPermission.Alarms, controller(alarms, hasAlarmKit = false))

        assertEquals(PermissionFlowState.NotGranted(NotGrantedReason.Unavailable), flow.start())
        assertEquals(0, alarms.requests)
    }

    @Test
    fun `an observer sees the answer of a request and a change made in Settings`() = runTest {
        val alarms = ScriptedAlarms()
        val port = FakeIosAuthorizationPort()
        val controller: PermissionController = controller(alarms, port = port)
        val (job, seen) = collecting(controller)

        controller.request(IosPermission.Alarms)
        runCurrent()
        alarms.state = IosAlarmAuthorizationStatus.Denied
        port.activate()
        runCurrent()
        job.cancel()

        assertEquals(
            listOf(PermissionStatus.NotDetermined, PermissionStatus.Granted, PermissionStatus.PermanentlyDenied),
            seen,
        )
    }

    @Test
    fun `openSettings opens the app's settings page`() = runTest {
        val port = FakeIosAuthorizationPort()

        assertEquals(true, controller(ScriptedAlarms(), port = port).openSettings(IosPermission.Alarms))
        assertEquals(listOf(UIApplicationOpenSettingsURLString), port.openedUrls)
    }
}
