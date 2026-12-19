package io.github.jamal_wia.kmptoolkit.permission

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** The concurrency rules K1-K9, each as a fixed interleaving. */
@OptIn(ExperimentalCoroutinesApi::class)
class PermissionRequestFlowConcurrencyTest {

    private val controller = ScriptedPermissionController()
    private val gate = CompletableDeferred<Unit>()

    private fun flow(policy: ExplanationPolicy = ExplanationPolicy()) =
        PermissionRequestFlow(CommonPermission.Camera, controller, policy)

    private val beforeFirst = PermissionFlowState.AwaitingExplanation(
        ExplanationMoment.BeforeFirstRequest, ExplanationNext.SystemDialog,
    )
    private val settingsOnly = PermissionFlowState.AwaitingExplanation(
        ExplanationMoment.SettingsOnly, ExplanationNext.AppSettings,
    )
    private val away = PermissionFlowState.AwaitingReturnFromSettings(ExplanationMoment.SettingsOnly)
    private val dialog = PermissionFlowState.Requesting(RequestSurface.SystemDialog)

    /** Holds every read of the platform until [gate] opens. */
    private fun holdReads() {
        controller.whileChecking = { gate.await() }
    }

    private fun TestScope.finish(vararg jobs: Job) {
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(jobs.all { it.isCompleted })
    }

    @Test
    fun `K1 a stale result never overwrites a newer state`() = runTest {
        controller.status = PermissionStatus.PermanentlyDenied
        val flow = flow()
        holdReads()
        val slow = launch { flow.start() }
        runCurrent()
        flow.restore(PermissionFlowState.Granted)

        finish(slow)

        assertEquals(PermissionFlowState.Granted, flow.state.value)
    }

    @Test
    fun `K2 two starts make one prompt`() = runTest {
        val flow = flow()
        holdReads()
        controller.whileRequesting = { CompletableDeferred<Unit>().await() }
        val first = launch { flow.start() }
        var second: PermissionFlowState? = null
        val other = launch { second = flow.start() }
        runCurrent()

        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, controller.requestCount)
        assertEquals(dialog, second)
        assertTrue(other.isCompleted)
        first.cancel()
    }

    @Test
    fun `K3 a double tapped accept asks once`() = runTest {
        val flow = flow(ExplanationPolicy(beforeFirstRequest = true))
        flow.start()
        holdReads()
        val first = launch { flow.explanationAccepted() }
        val second = launch { flow.explanationAccepted() }
        runCurrent()

        finish(first, second)

        assertEquals(1, controller.requestCount)
    }

    @Test
    fun `K3 a double tapped accept opens one settings screen`() = runTest {
        controller.status = PermissionStatus.PermanentlyDenied
        val flow = flow()
        flow.start()
        holdReads()
        val first = launch { flow.explanationAccepted() }
        val second = launch { flow.explanationAccepted() }
        runCurrent()

        finish(first, second)

        assertEquals(1, controller.openedSettings.size)
        assertEquals(away, flow.state.value)
    }

    @Test
    fun `K4 a decline that comes first wins over the accept in flight`() = runTest {
        val flow = flow(ExplanationPolicy(beforeFirstRequest = true))
        flow.start()
        holdReads()
        var accepted: PermissionFlowState? = null
        val accepting = launch { accepted = flow.explanationAccepted() }
        runCurrent()
        val declined: PermissionFlowState = flow.explanationDeclined()

        finish(accepting)

        assertEquals(declined, accepted)
        assertEquals(declined, flow.state.value)
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `K4 a decline cannot overwrite a request already made`() = runTest {
        val flow = flow(ExplanationPolicy(beforeFirstRequest = true))
        flow.start()
        controller.whileRequesting = { gate.await() }
        val accepting = launch { flow.explanationAccepted() }
        runCurrent()

        assertEquals(dialog, flow.explanationDeclined())
        finish(accepting)
        assertEquals(PermissionFlowState.Granted, flow.state.value)
    }

    @Test
    fun `K5 a refresh during a tap does not swallow the tap`() = runTest {
        val flow = flow(ExplanationPolicy(beforeFirstRequest = true))
        flow.start()
        holdReads()
        val accepting = launch { flow.explanationAccepted() }
        runCurrent()
        controller.whileChecking = null
        assertEquals(beforeFirst, flow.refresh())

        finish(accepting)

        assertEquals(1, controller.requestCount)
        assertEquals(PermissionFlowState.Granted, flow.state.value)
    }

    @Test
    fun `K6 a reset during a settings trip leaves a later refresh silent`() = runTest {
        controller.status = PermissionStatus.PermanentlyDenied
        val flow = flow()
        flow.start()
        flow.explanationAccepted()

        flow.reset()

        assertEquals(PermissionFlowState.Idle, flow.refresh())
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `K7 the second flow of a permission asks nothing once the first was answered`() = runTest {
        val policy = ExplanationPolicy(beforeFirstRequest = true)
        val first = flow(policy)
        val second = flow(policy)
        first.start()
        second.start()

        first.explanationAccepted()

        assertEquals(PermissionFlowState.Granted, second.explanationAccepted())
        assertEquals(1, controller.requestCount)
    }

    @Test
    fun `K8 a restore never lands over a flow that moved`() = runTest {
        val flow = flow()
        controller.whileRequesting = { gate.await() }
        val running = launch { flow.start() }
        runCurrent()

        assertEquals(dialog, flow.restore(settingsOnly))

        finish(running)
        assertEquals(PermissionFlowState.Granted, flow.state.value)
    }

    @Test
    fun `K9 a refresh that resolves a trip first does not swallow the tap`() = resolveTripTwice(refreshFirst = true)

    @Test
    fun `K9 a start that resolves a trip first prompts once`() = resolveTripTwice(refreshFirst = false)

    private fun resolveTripTwice(refreshFirst: Boolean) = runTest {
        val flow = flow()
        flow.restore(away)
        holdReads()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val calls: List<suspend () -> Unit> = listOf({ flow.refresh() }, { flow.start() })
        val jobs = (if (refreshFirst) calls else calls.reversed()).map { call -> launch(dispatcher) { call() } }
        runCurrent()

        finish(*jobs.toTypedArray())

        assertEquals(1, controller.requestCount)
        assertEquals(PermissionFlowState.Granted, flow.state.value)
    }

    @Test
    fun `K5 a start during a tap does not swallow the tap`() = runTest {
        val flow = flow(ExplanationPolicy(beforeFirstRequest = true))
        flow.start()
        holdReads()
        val accepting = launch { flow.explanationAccepted() }
        runCurrent()
        controller.whileChecking = null
        assertEquals(beforeFirst, flow.start())

        finish(accepting)

        assertEquals(1, controller.requestCount)
        assertEquals(PermissionFlowState.Granted, flow.state.value)
    }

    @Test
    fun `K5 a refresh that drops the explanation does not swallow the tap`() = runTest {
        controller.status = PermissionStatus.PermanentlyDenied
        val flow = flow()
        flow.start()
        // The user set the permission back to "ask every time" elsewhere.
        controller.status = PermissionStatus.NotDetermined
        holdReads()
        val accepting = launch { flow.explanationAccepted() }
        runCurrent()
        controller.whileChecking = null
        assertEquals(PermissionFlowState.Idle, flow.refresh())

        finish(accepting)

        assertEquals(1, controller.requestCount)
        assertEquals(PermissionFlowState.Granted, flow.state.value)
    }

    @Test
    fun `K6 a reset during a tap wins over it`() = runTest {
        controller.status = PermissionStatus.PermanentlyDenied
        val flow = flow()
        flow.start()
        controller.status = PermissionStatus.NotDetermined
        holdReads()
        val accepting = launch { flow.explanationAccepted() }
        runCurrent()
        controller.whileChecking = null
        flow.refresh()
        flow.reset()

        finish(accepting)

        assertEquals(0, controller.requestCount)
        assertEquals(PermissionFlowState.Idle, flow.state.value)
    }
}
