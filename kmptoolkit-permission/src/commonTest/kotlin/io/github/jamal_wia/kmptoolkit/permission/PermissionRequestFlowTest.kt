package io.github.jamal_wia.kmptoolkit.permission

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * The screen-level scenarios of [PermissionRequestFlow], ported from the 7.x table. One test per row of
 * the transition table is in [PermissionRequestFlowTableTest].
 *
 * | 7.x | now |
 * |---|---|
 * | `AwaitingRationale` | `AwaitingExplanation(AfterRefusal, SystemDialog)` |
 * | `explanationAccepted()` / `explanationDeclined()` | `explanationAccepted()` / `explanationDeclined()` |
 * | `AwaitingSettings` | `AwaitingExplanation(SettingsOnly, AppSettings)` |
 * | `openSettings()` | `explanationAccepted()`, then `AwaitingReturnFromSettings(SettingsOnly)` |
 * | `settingsDeclined()` | `explanationDeclined()` |
 * | `Denied` | `NotGranted(RefusedInSystemUi)` or `NotGranted(Declined(moment))` |
 * | `Unavailable` | `NotGranted(Unavailable)` or `NotGranted(Restricted)` |
 * | `Requesting` | `Requesting(surface)` |
 * | `refresh()` keeps waiting for settings | resolves the trip: `NotGranted(StillMissingAfterSettings)` |
 * | `refresh()` re-raises a rationale or settings prompt, or clears `Denied` | leaves `Idle` and `NotGranted` alone |
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PermissionRequestFlowTest {

    private val rationale: PermissionFlowState =
        PermissionFlowState.AwaitingExplanation(ExplanationMoment.AfterRefusal, ExplanationNext.SystemDialog)
    private val settingsPrompt: PermissionFlowState =
        PermissionFlowState.AwaitingExplanation(ExplanationMoment.SettingsOnly, ExplanationNext.AppSettings)
    private val awayInSettings: PermissionFlowState =
        PermissionFlowState.AwaitingReturnFromSettings(ExplanationMoment.SettingsOnly)
    private val requesting: PermissionFlowState = PermissionFlowState.Requesting(RequestSurface.SystemDialog)
    private val refused: PermissionFlowState =
        PermissionFlowState.NotGranted(NotGrantedReason.RefusedInSystemUi)

    private fun declinedAt(moment: ExplanationMoment): PermissionFlowState =
        PermissionFlowState.NotGranted(NotGrantedReason.Declined(moment))

    private fun flowFor(
        controller: ScriptedPermissionController,
        permission: Permission = CommonPermission.Microphone,
    ): PermissionRequestFlow = PermissionRequestFlow(permission, controller)

    // --- Construction -------------------------------------------------------------------------

    @Test
    fun `a fresh flow is idle and has asked the platform nothing`() {
        val controller = ScriptedPermissionController()

        val flow: PermissionRequestFlow = flowFor(controller)

        assertEquals(PermissionFlowState.Idle, flow.state.value)
        assertEquals(0, controller.checkCount)
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `a flow reports the permission it was built for`() {
        assertEquals(
            CommonPermission.Camera,
            flowFor(ScriptedPermissionController(), CommonPermission.Camera).permission,
        )
    }

    // --- start: the four statuses -------------------------------------------------------------

    @Test
    fun `start on a granted permission finishes without showing a dialog`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.Granted)
        val flow: PermissionRequestFlow = flowFor(controller)

        assertEquals(PermissionFlowState.Granted, flow.start())
        assertEquals(PermissionFlowState.Granted, flow.state.value)
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `start on a permanently denied permission asks for settings without showing a dialog`() =
        runTest {
            val controller = ScriptedPermissionController(status = PermissionStatus.PermanentlyDenied)
            val flow: PermissionRequestFlow = flowFor(controller)

            assertEquals(settingsPrompt, flow.start())
            assertEquals(0, controller.requestCount)
        }

    @Test
    fun `start stops for a rationale when the platform asks for one`() = runTest {
        val controller =
            ScriptedPermissionController(status = PermissionStatus.Denied(explainFirst = true))
        val flow: PermissionRequestFlow = flowFor(controller)

        assertEquals(rationale, flow.start())
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `start requests straight away when denied without a rationale`() = runTest {
        val controller = ScriptedPermissionController(
            status = PermissionStatus.Denied(explainFirst = false),
            requestOutcome = PermissionStatus.Granted,
        )
        val flow: PermissionRequestFlow = flowFor(controller)

        assertEquals(PermissionFlowState.Granted, flow.start())
        assertEquals(1, controller.requestCount)
    }

    @Test
    fun `start requests straight away when the permission was never asked for`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.NotDetermined)
        val flow: PermissionRequestFlow = flowFor(controller)

        flow.start()

        assertEquals(1, controller.requestCount)
    }

    // --- The request outcome ------------------------------------------------------------------

    @Test
    fun `a granted request lands on granted`() = runTest {
        val controller = ScriptedPermissionController(requestOutcome = PermissionStatus.Granted)

        assertEquals(PermissionFlowState.Granted, flowFor(controller).start())
    }

    @Test
    fun `a permanently denied request lands on the settings prompt`() = runTest {
        val controller = ScriptedPermissionController(requestOutcome = PermissionStatus.PermanentlyDenied)

        assertEquals(settingsPrompt, flowFor(controller).start())
    }

    @Test
    fun `a refused request lands on denied rather than looping back to the rationale`() = runTest {
        val controller = ScriptedPermissionController(
            requestOutcome = PermissionStatus.Denied(explainFirst = true),
        )

        assertEquals(refused, flowFor(controller).start())
    }

    @Test
    fun `a request that produced no answer at all lands on denied`() = runTest {
        val controller = ScriptedPermissionController(requestOutcome = PermissionStatus.NotDetermined)

        assertEquals(refused, flowFor(controller).start())
    }

    // --- Requesting is observable and exclusive -----------------------------------------------

    @Test
    fun `the requesting state is published while the dialog is up and locks the flow`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val controller = ScriptedPermissionController(requestOutcome = PermissionStatus.Granted)
        controller.whileRequesting = { gate.await() }
        val flow: PermissionRequestFlow = flowFor(controller)

        val running = launch { flow.start() }
        runCurrent()

        assertEquals(requesting, flow.state.value)
        assertEquals(requesting, flow.start())
        assertEquals(requesting, flow.refresh())
        assertEquals(requesting, flow.reset())
        assertEquals(requesting, flow.explanationAccepted())
        assertEquals(requesting, flow.explanationDeclined())
        assertEquals(requesting, flow.restore(PermissionFlowState.Granted))
        assertEquals(1, controller.requestCount)

        gate.complete(Unit)
        running.join()

        assertEquals(PermissionFlowState.Granted, flow.state.value)
    }

    @Test
    fun `a full run publishes idle then requesting then the outcome`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val controller = ScriptedPermissionController(requestOutcome = PermissionStatus.PermanentlyDenied)
        controller.whileRequesting = { gate.await() }
        val flow: PermissionRequestFlow = flowFor(controller)
        val seen: MutableList<PermissionFlowState> = mutableListOf(flow.state.value)

        val running = launch { flow.start() }
        runCurrent()
        seen += flow.state.value
        gate.complete(Unit)
        running.join()
        seen += flow.state.value

        assertEquals(
            listOf(
                PermissionFlowState.Idle,
                requesting,
                settingsPrompt,
            ),
            seen,
        )
    }

    // --- The rationale branch -----------------------------------------------------------------

    @Test
    fun `acknowledging the rationale shows the dialog`() = runTest {
        val controller = ScriptedPermissionController(
            status = PermissionStatus.Denied(explainFirst = true),
            requestOutcome = PermissionStatus.Granted,
        )
        val flow: PermissionRequestFlow = flowFor(controller)
        flow.start()

        assertEquals(PermissionFlowState.Granted, flow.explanationAccepted())
        assertEquals(1, controller.requestCount)
    }

    @Test
    fun `dismissing the rationale ends the flow without a dialog`() = runTest {
        val controller =
            ScriptedPermissionController(status = PermissionStatus.Denied(explainFirst = true))
        val flow: PermissionRequestFlow = flowFor(controller)
        flow.start()

        assertEquals(declinedAt(ExplanationMoment.AfterRefusal), flow.explanationDeclined())
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `acknowledging a rationale nobody asked for does nothing`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.Granted)
        val flow: PermissionRequestFlow = flowFor(controller)
        flow.start()

        assertEquals(PermissionFlowState.Granted, flow.explanationAccepted())
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `dismissing a rationale nobody asked for does nothing`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.PermanentlyDenied)
        val flow: PermissionRequestFlow = flowFor(controller)
        flow.start()

        flow.explanationAccepted()

        assertEquals(awayInSettings, flow.explanationDeclined())
    }

    @Test
    fun `a double-tapped rationale button requests only once`() = runTest {
        val controller = ScriptedPermissionController(
            status = PermissionStatus.Denied(explainFirst = true),
            requestOutcome = PermissionStatus.Granted,
        )
        val flow: PermissionRequestFlow = flowFor(controller)
        flow.start()

        flow.explanationAccepted()
        flow.explanationAccepted()

        assertEquals(1, controller.requestCount)
    }

    // --- The settings branch ------------------------------------------------------------------

    @Test
    fun `accepting the settings prompt opens settings and waits for the return`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.PermanentlyDenied)
        val flow: PermissionRequestFlow = flowFor(controller)
        flow.start()

        assertEquals(awayInSettings, flow.explanationAccepted())
        assertEquals(1, controller.openedSettings.size)
        assertEquals(awayInSettings, flow.state.value)
    }

    @Test
    fun `accepting outside an explanation opens nothing`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.Granted)
        val flow: PermissionRequestFlow = flowFor(controller)
        flow.start()

        assertEquals(PermissionFlowState.Granted, flow.explanationAccepted())
        assertEquals(0, controller.openedSettings.size)
    }

    @Test
    fun `a settings screen that cannot be opened is reported rather than assumed`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.PermanentlyDenied)
        controller.settingsAvailable = false
        val flow: PermissionRequestFlow = flowFor(controller)
        flow.start()

        assertEquals(
            PermissionFlowState.NotGranted(NotGrantedReason.SettingsUnavailable),
            flow.explanationAccepted(),
        )
        assertEquals(1, controller.openedSettings.size)
    }

    @Test
    fun `declining the settings trip ends the flow`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.PermanentlyDenied)
        val flow: PermissionRequestFlow = flowFor(controller)
        flow.start()

        assertEquals(declinedAt(ExplanationMoment.SettingsOnly), flow.explanationDeclined())
        assertEquals(0, controller.openedSettings.size)
    }

    @Test
    fun `declining while away in settings does nothing`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.PermanentlyDenied)
        val flow: PermissionRequestFlow = flowFor(controller)
        flow.start()
        flow.explanationAccepted()

        assertEquals(awayInSettings, flow.explanationDeclined())
    }

    // --- refresh ------------------------------------------------------------------------------

    @Test
    fun `refresh reports a permission granted in settings`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.PermanentlyDenied)
        val flow: PermissionRequestFlow = flowFor(controller)
        flow.start()
        flow.explanationAccepted()

        controller.status = PermissionStatus.Granted

        assertEquals(PermissionFlowState.Granted, flow.refresh())
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `refresh ends the trip when the user changed nothing in settings`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.PermanentlyDenied)
        val flow: PermissionRequestFlow = flowFor(controller)
        flow.start()
        flow.explanationAccepted()

        assertEquals(
            PermissionFlowState.NotGranted(
                NotGrantedReason.StillMissingAfterSettings(ExplanationMoment.SettingsOnly),
            ),
            flow.refresh(),
        )
    }

    @Test
    fun `refresh of an idle flow does not raise an explanation`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.NotDetermined)
        val flow: PermissionRequestFlow = flowFor(controller)

        controller.status = PermissionStatus.Denied(explainFirst = true)

        assertEquals(PermissionFlowState.Idle, flow.refresh())
    }

    @Test
    fun `refresh reports idle for a permission that can simply be asked for`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.NotDetermined)

        assertEquals(PermissionFlowState.Idle, flowFor(controller).refresh())
    }

    @Test
    fun `refresh reports idle for a denial the platform does not want explained`() = runTest {
        val controller =
            ScriptedPermissionController(status = PermissionStatus.Denied(explainFirst = false))

        assertEquals(PermissionFlowState.Idle, flowFor(controller).refresh())
    }

    @Test
    fun `refresh keeps a denial the user made in this flow`() =
        runTest {
            val controller = ScriptedPermissionController(status = PermissionStatus.PermanentlyDenied)
            val flow: PermissionRequestFlow = flowFor(controller)
            flow.start()
            flow.explanationDeclined()

            controller.status = PermissionStatus.NotDetermined

            assertEquals(declinedAt(ExplanationMoment.SettingsOnly), flow.refresh())
        }

    @Test
    fun `refresh catches a permission revoked while the app was backgrounded`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.Granted)
        val flow: PermissionRequestFlow = flowFor(controller)
        flow.start()
        assertEquals(PermissionFlowState.Granted, flow.state.value)

        controller.status = PermissionStatus.NotDetermined

        assertEquals(PermissionFlowState.Idle, flow.refresh())
    }

    @Test
    fun `refresh catches a permission turned off in settings while the app was backgrounded`() =
        runTest {
            val controller = ScriptedPermissionController(status = PermissionStatus.Granted)
            val flow: PermissionRequestFlow = flowFor(controller)
            flow.start()

            controller.status = PermissionStatus.PermanentlyDenied

            assertEquals(PermissionFlowState.Idle, flow.refresh())
        }

    // --- reset --------------------------------------------------------------------------------

    @Test
    fun `reset returns to idle from every resting state`() = runTest {
        val statuses: List<PermissionStatus> = listOf(
            PermissionStatus.Granted,
            PermissionStatus.PermanentlyDenied,
            PermissionStatus.Denied(explainFirst = true),
            PermissionStatus.NotDetermined,
        )

        statuses.forEach { status ->
            val flow: PermissionRequestFlow = flowFor(
                ScriptedPermissionController(
                    status = status,
                    requestOutcome = PermissionStatus.Denied(explainFirst = false),
                ),
            )
            flow.start()

            assertEquals(PermissionFlowState.Idle, flow.reset(), "status=$status")
        }
    }

    @Test
    fun `reset asks the platform nothing`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.Granted)
        val flow: PermissionRequestFlow = flowFor(controller)
        flow.start()
        val checksBefore: Int = controller.checkCount

        flow.reset()

        assertEquals(checksBefore, controller.checkCount)
    }

    // --- Sequences a real screen produces -----------------------------------------------------

    @Test
    fun `a first refusal becomes a rationale on the next attempt rather than a settings prompt`() =
        runTest {
            val controller = ScriptedPermissionController(
                status = PermissionStatus.NotDetermined,
                requestOutcome = PermissionStatus.Denied(explainFirst = true),
            )
            val flow: PermissionRequestFlow = flowFor(controller)

            assertEquals(refused, flow.start())
            assertEquals(rationale, flow.start())
        }

    @Test
    fun `a second refusal becomes a settings prompt rather than another rationale`() = runTest {
        val controller = ScriptedPermissionController(
            status = PermissionStatus.Denied(explainFirst = true),
            requestOutcome = PermissionStatus.PermanentlyDenied,
        )
        val flow: PermissionRequestFlow = flowFor(controller)
        assertEquals(rationale, flow.start())

        assertEquals(settingsPrompt, flow.explanationAccepted())
        controller.status = PermissionStatus.PermanentlyDenied
        assertEquals(settingsPrompt, flow.start())
    }

    @Test
    fun `a granted permission is never asked for again however often start is called`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.Granted)
        val flow: PermissionRequestFlow = flowFor(controller)

        repeat(3) { flow.start() }

        assertEquals(0, controller.requestCount)
        assertEquals(PermissionFlowState.Granted, flow.state.value)
    }

    @Test
    fun `two flows over one controller track their own permissions independently`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.Granted)
        val microphone: PermissionRequestFlow = flowFor(controller, CommonPermission.Microphone)
        val camera: PermissionRequestFlow = flowFor(controller, CommonPermission.Camera)

        microphone.start()

        assertEquals(PermissionFlowState.Granted, microphone.state.value)
        assertEquals(PermissionFlowState.Idle, camera.state.value)
    }

    // --- 3.0: Limited, Restricted, Unavailable ------------------------------------------------

    @Test
    fun `start on a limited permission lands on limited without showing a dialog`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.Limited)

        assertEquals(PermissionFlowState.Limited, flowFor(controller).start())
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `start from limited re-checks and stays limited without asking to widen the grant`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.Limited)
        val flow: PermissionRequestFlow = flowFor(controller)
        assertEquals(PermissionFlowState.Limited, flow.start())
        val checksBefore: Int = controller.checkCount

        assertEquals(PermissionFlowState.Limited, flow.start())

        assertEquals(checksBefore + 1, controller.checkCount, "start() from Limited did not re-check")
        assertEquals(0, controller.requestCount, "start() from Limited asked to widen the grant")
        assertEquals(PermissionFlowState.Limited, flow.state.value)
    }

    @Test
    fun `start on a restricted or unavailable permission ends without a dialog`() = runTest {
        listOf(
            PermissionStatus.Restricted to NotGrantedReason.Restricted,
            PermissionStatus.Unavailable to NotGrantedReason.Unavailable,
        ).forEach { (status, reason) ->
            val controller = ScriptedPermissionController(status = status)

            assertEquals(PermissionFlowState.NotGranted(reason), flowFor(controller).start(), "status=$status")
            assertEquals(0, controller.requestCount, "status=$status")
        }
    }

    @Test
    fun `a request that comes back limited lands on limited`() = runTest {
        val controller = ScriptedPermissionController(requestOutcome = PermissionStatus.Limited)

        assertEquals(PermissionFlowState.Limited, flowFor(controller).start())
    }

    @Test
    fun `a request that comes back restricted or unavailable ends with that reason`() = runTest {
        listOf(
            PermissionStatus.Restricted to NotGrantedReason.Restricted,
            PermissionStatus.Unavailable to NotGrantedReason.Unavailable,
        ).forEach { (outcome, reason) ->
            val controller = ScriptedPermissionController(requestOutcome = outcome)

            assertEquals(PermissionFlowState.NotGranted(reason), flowFor(controller).start(), "outcome=$outcome")
        }
    }

    @Test
    fun `refresh reports limited and drops it when the grant goes`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.Limited)
        val flow: PermissionRequestFlow = flowFor(controller)

        assertEquals(PermissionFlowState.Limited, flow.refresh())
        controller.status = PermissionStatus.Restricted
        assertEquals(PermissionFlowState.Idle, flow.refresh())
        controller.status = PermissionStatus.Unavailable
        assertEquals(PermissionFlowState.Idle, flow.refresh())
    }

    @Test
    fun `opening settings opens them for the flow's own permission`() = runTest {
        val controller = ScriptedPermissionController(status = PermissionStatus.PermanentlyDenied)
        val flow: PermissionRequestFlow = flowFor(controller, CommonPermission.Camera)
        flow.start()

        flow.explanationAccepted()

        assertEquals(listOf<Permission>(CommonPermission.Camera), controller.openedSettings)
    }

    // --- cancellation and concurrent drivers ---------------------------------------------------

    @Test
    fun `a caller cancelled while the dialog is up returns the flow to idle and it can start again`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val controller = ScriptedPermissionController(requestOutcome = PermissionStatus.Granted)
        controller.whileRequesting = { gate.await() }
        val flow: PermissionRequestFlow = flowFor(controller)

        val running = launch { flow.start() }
        runCurrent()
        assertEquals(requesting, flow.state.value)
        running.cancelAndJoin()

        assertEquals(PermissionFlowState.Idle, flow.state.value)
        controller.whileRequesting = null
        assertEquals(PermissionFlowState.Granted, flow.start())
        assertEquals(2, controller.requestCount)
    }

    @Test
    fun `a refresh that was reading the status does not overwrite a start that finished meanwhile`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val controller = ScriptedPermissionController(status = PermissionStatus.NotDetermined)
        val flow: PermissionRequestFlow = flowFor(controller)
        controller.whileChecking = { gate.await() }

        val refreshing = launch { flow.refresh() }
        runCurrent()
        controller.whileChecking = null
        assertEquals(PermissionFlowState.Granted, flow.start())
        gate.complete(Unit)
        refreshing.join()

        assertEquals(PermissionFlowState.Granted, flow.state.value, "the stale refresh overwrote the outcome")
    }
}
