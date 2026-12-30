package io.github.jamal_wia.kmptoolkit.permission

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * The one request of a return from settings, for a permission that may still prompt although it reads
 * `PermanentlyDenied` ("Ask every time" on Android).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PermissionRequestFlowAskAgainTest {

    private val controller = ScriptedPermissionController(
        status = PermissionStatus.PermanentlyDenied,
        requestOutcome = PermissionStatus.PermanentlyDenied,
    ).apply { mayPrompt = true }

    private val away = PermissionFlowState.AwaitingReturnFromSettings(ExplanationMoment.SettingsOnly)
    private val dialog = PermissionFlowState.Requesting(RequestSurface.SystemDialog)
    private val stillMissing = PermissionFlowState.AwaitingExplanation(
        ExplanationMoment.StillMissingAfterSettings(ExplanationMoment.SettingsOnly),
        ExplanationNext.AppSettings,
    )

    private val explains = ExplanationPolicy(stillMissingAfterSettings = true)

    private suspend fun awayFlow(policy: ExplanationPolicy = explains): PermissionRequestFlow {
        val flow = PermissionRequestFlow(CommonPermission.Camera, controller, policy)
        flow.start()
        assertEquals(away, flow.explanationAccepted())
        assertEquals(0, controller.requestCount, "nothing is asked before the trip")
        return flow
    }

    private val ends = ExplanationPolicy(settingsOnly = false)
    private val permanent = PermissionFlowState.NotGranted(NotGrantedReason.PermanentlyDenied)

    private fun endingFlow() = PermissionRequestFlow(CommonPermission.Camera, controller, ends)

    @Test
    fun `with no settings moment each tap asks once and a resume asks nothing`(): TestResult = runTest {
        val flow = endingFlow()

        assertEquals(permanent, flow.start())
        assertEquals(1, controller.requestCount)
        assertEquals(permanent, flow.refresh())
        assertEquals(1, controller.requestCount)
        assertEquals(permanent, flow.start())
        assertEquals(2, controller.requestCount)
    }

    @Test
    fun `with no settings moment a tap after Ask every time is granted by the dialog`(): TestResult = runTest {
        val flow = endingFlow()
        flow.start()
        controller.requestOutcome = PermissionStatus.Granted

        assertEquals(PermissionFlowState.Granted, flow.start())
    }

    @Test
    fun `with no settings moment a permission that cannot prompt is not asked on a tap`(): TestResult = runTest {
        controller.mayPrompt = false

        assertEquals(permanent, endingFlow().start())
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `an answer with nothing on screen is still missing after settings`(): TestResult = runTest {
        val flow = awayFlow()

        assertEquals(stillMissing, flow.refresh())
        assertEquals(stillMissing, flow.refresh())
        assertEquals(stillMissing, flow.start())
        assertEquals(1, controller.requestCount, "one request per trip")
    }

    @Test
    fun `a policy that does not explain ends the flow after the one request`(): TestResult = runTest {
        val flow = awayFlow(ExplanationPolicy(stillMissingAfterSettings = false))

        assertEquals(
            PermissionFlowState.NotGranted(
                NotGrantedReason.StillMissingAfterSettings(ExplanationMoment.SettingsOnly),
            ),
            flow.refresh(),
        )
        assertEquals(1, controller.requestCount)
    }

    @Test
    fun `a grant in the dialog ends the flow as granted`(): TestResult = runTest {
        val flow = awayFlow()
        controller.requestOutcome = PermissionStatus.Granted

        assertEquals(PermissionFlowState.Granted, flow.refresh())
    }

    @Test
    fun `start on the return asks the same way`(): TestResult = runTest {
        val flow = awayFlow()
        controller.requestOutcome = PermissionStatus.Granted

        assertEquals(PermissionFlowState.Granted, flow.start())
        assertEquals(1, controller.requestCount)
    }

    @Test
    fun `a refusal made in the dialog is a refusal in system UI`(): TestResult = runTest {
        val flow = awayFlow()
        controller.requestOutcome = PermissionStatus.Denied(explainFirst = true)

        assertEquals(PermissionFlowState.NotGranted(NotGrantedReason.RefusedInSystemUi), flow.refresh())
    }

    @Test
    fun `each new trip asks once more`(): TestResult = runTest {
        val flow = awayFlow()
        flow.refresh()
        flow.explanationAccepted()

        assertEquals(stillMissing, flow.refresh())
        assertEquals(2, controller.requestCount)
    }

    @Test
    fun `a permission that cannot prompt is not asked`(): TestResult = runTest {
        controller.mayPrompt = false
        val flow = awayFlow()

        assertEquals(stillMissing, flow.refresh())
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `a grant found on the return needs no request`(): TestResult = runTest {
        val flow = awayFlow()
        controller.status = PermissionStatus.Granted

        assertEquals(PermissionFlowState.Granted, flow.refresh())
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `a trip for a switched off service asks nothing`(): TestResult = runTest {
        controller.availability =
            PermissionAvailability.ServiceDisabled(DeviceService.Location, canOpenSettings = true)
        val policy = ExplanationPolicy(serviceDisabled = AvailabilityHandling.Explain)
        val flow = PermissionRequestFlow(CommonPermission.Location, controller, policy)
        flow.start()
        assertEquals(
            PermissionFlowState.AwaitingReturnFromSettings(ExplanationMoment.ServiceDisabled(DeviceService.Location)),
            flow.explanationAccepted(),
        )

        flow.refresh()

        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `while the request is up every method leaves the flow alone`(): TestResult = runTest {
        val flow = awayFlow()
        val gate = CompletableDeferred<Unit>()
        controller.whileRequesting = { gate.await() }
        val asking: Job = launch { flow.refresh() }
        runCurrent()

        assertEquals(dialog, flow.state.value)
        assertEquals(dialog, flow.refresh())
        assertEquals(dialog, flow.start())
        assertEquals(dialog, flow.reset())
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(true, asking.isCompleted)
        assertEquals(stillMissing, flow.state.value)
        assertEquals(1, controller.requestCount)
    }

    @Test
    fun `two returns reported at once make one request`(): TestResult = runTest {
        val flow = awayFlow()
        val read = CompletableDeferred<Unit>()
        controller.whileChecking = { read.await() }
        val first: Job = launch { flow.refresh() }
        val second: Job = launch { flow.refresh() }
        runCurrent()

        read.complete(Unit)
        advanceUntilIdle()

        assertEquals(true, first.isCompleted && second.isCompleted)
        assertEquals(1, controller.requestCount)
    }

    @Test
    fun `a cancelled request leaves the trip still missing and the next read asks nothing`(): TestResult = runTest {
        val flow = awayFlow()
        controller.whileRequesting = { CompletableDeferred<Unit>().await() }
        val asking: Job = launch { flow.refresh() }
        runCurrent()

        asking.cancelAndJoin()

        assertEquals(stillMissing, flow.state.value)
        assertEquals(stillMissing, flow.refresh())
        assertEquals(1, controller.requestCount)
        controller.status = PermissionStatus.Granted
        assertEquals(PermissionFlowState.Granted, flow.refresh(), "the answer given meanwhile is read")
    }

    @Test
    fun `a throwing controller reaches the caller and leaves the trip still missing`(): TestResult = runTest {
        val flow = awayFlow()
        controller.whileRequesting = { error("broken") }

        assertFailsWith<IllegalStateException> { flow.refresh() }

        assertEquals(stillMissing, flow.state.value)
    }

    @Test
    fun `a trip restored into a new flow asks once`(): TestResult = runTest {
        val flow = PermissionRequestFlow(CommonPermission.Camera, controller, explains)
        flow.restore(PermissionFlowState.fromSavedString(away.toSavedString())!!)

        assertEquals(stillMissing, flow.refresh())
        assertEquals(1, controller.requestCount)
    }
}
