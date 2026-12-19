package io.github.jamal_wia.kmptoolkit.permission

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** One test per row (T1-T30) of the transition table, with the answer mapping of a system request. */
@OptIn(ExperimentalCoroutinesApi::class)
class PermissionRequestFlowTableTest {

    private val controller = ScriptedPermissionController()

    private fun flow(
        policy: ExplanationPolicy = ExplanationPolicy(),
        requiresFullAccess: Boolean = false,
    ) = PermissionRequestFlow(CommonPermission.Location, controller, policy, requiresFullAccess)

    private val everyStop = ExplanationPolicy(
        beforeFirstRequest = true,
        partialGrant = true,
        restricted = true,
        stillMissingAfterSettings = true,
        serviceDisabled = AvailabilityHandling.Explain,
        hardwareAbsent = AvailabilityHandling.Explain,
    )
    private val serviceOff = PermissionAvailability.ServiceDisabled(DeviceService.Location, canOpenSettings = true)
    private val serviceMoment = ExplanationMoment.ServiceDisabled(DeviceService.Location)

    private fun asked(moment: ExplanationMoment, next: ExplanationNext) =
        PermissionFlowState.AwaitingExplanation(moment, next)

    private fun ended(reason: NotGrantedReason) = PermissionFlowState.NotGranted(reason)

    private fun away(trip: ExplanationMoment) = PermissionFlowState.AwaitingReturnFromSettings(trip)

    private val settingsOnly = asked(ExplanationMoment.SettingsOnly, ExplanationNext.AppSettings)
    private val beforeFirst = asked(ExplanationMoment.BeforeFirstRequest, ExplanationNext.SystemDialog)

    /** A flow put straight into [state]. */
    private fun at(state: PermissionFlowState, policy: ExplanationPolicy = everyStop, full: Boolean = false) =
        flow(policy, full).also { assertEquals(state, it.restore(state)) }

    private fun TestScope.requesting(flow: PermissionRequestFlow) = launch {
        controller.whileRequesting = { awaitCancellation() }
        flow.start()
    }.also { runCurrent() }

    @Test
    fun `T1 nothing moves a flow that is requesting`() = runTest {
        val flow = flow()
        val running = requesting(flow)
        val busy = PermissionFlowState.Requesting(RequestSurface.SystemDialog)

        assertEquals(busy, flow.start())
        assertEquals(busy, flow.refresh())
        assertEquals(busy, flow.reset())
        assertEquals(busy, flow.explanationAccepted())
        assertEquals(busy, flow.explanationDeclined())
        assertEquals(busy, flow.restore(PermissionFlowState.Granted))
        assertEquals(1, controller.requestCount)
        running.cancelAndJoin()
    }

    @Test
    fun `T2 start publishes what the read decides from every resting state`() = runTest {
        val froms = listOf(
            PermissionFlowState.Idle,
            PermissionFlowState.Granted,
            PermissionFlowState.Limited,
            ended(NotGrantedReason.RefusedInSystemUi),
            settingsOnly,
        )
        froms.forEach { from ->
            controller.status = PermissionStatus.Restricted
            val flow = if (from == PermissionFlowState.Idle) flow(everyStop) else at(from)

            assertEquals(asked(ExplanationMoment.Restricted, ExplanationNext.None), flow.start(), "from=$from")
        }
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `T3 start requests when the decision is a request`() = runTest {
        val gate = CompletableDeferred<Unit>()
        controller.whileRequesting = { gate.await() }
        val flow = flow()
        val running = launch { flow.start() }
        runCurrent()

        assertEquals(PermissionFlowState.Requesting(RequestSurface.SystemDialog), flow.state.value)
        gate.complete(Unit)
        running.join()
        assertEquals(PermissionFlowState.Granted, flow.state.value)
    }

    @Test
    fun `T4 start resolves a pending trip and asks when nothing is left but asking`() = runTest {
        controller.status = PermissionStatus.PermanentlyDenied
        val trip = ExplanationMoment.SettingsOnly
        assertEquals(
            asked(ExplanationMoment.StillMissingAfterSettings(trip), ExplanationNext.AppSettings),
            at(away(trip)).start(),
        )
        controller.status = PermissionStatus.NotDetermined
        assertEquals(PermissionFlowState.Granted, at(away(trip), ExplanationPolicy()).start())
        assertEquals(1, controller.requestCount)
    }

    @Test
    fun `T5 accepting shows the new fact when the question changed`() = runTest {
        controller.status = PermissionStatus.Granted
        assertEquals(PermissionFlowState.Granted, at(settingsOnly).explanationAccepted())

        controller.status = PermissionStatus.Restricted
        assertEquals(
            asked(ExplanationMoment.Restricted, ExplanationNext.None),
            at(settingsOnly).explanationAccepted(),
        )
        assertEquals(0, controller.openedSettings.size)
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `T6 accepting asks when the moment vanished and only asking is left`() = runTest {
        controller.status = PermissionStatus.NotDetermined

        assertEquals(PermissionFlowState.Granted, at(settingsOnly, ExplanationPolicy()).explanationAccepted())
        assertEquals(1, controller.requestCount)
    }

    @Test
    fun `T7 accepting a dialog or screen moment requests it`() = runTest {
        controller.status = PermissionStatus.NotDetermined
        assertEquals(PermissionFlowState.Granted, at(beforeFirst).explanationAccepted())

        controller.status = PermissionStatus.NotDetermined
        controller.surface = RequestSurface.SystemScreen
        val gate = CompletableDeferred<Unit>()
        controller.whileRequesting = { gate.await() }
        val flow = at(asked(ExplanationMoment.BeforeSettingsScreen, ExplanationNext.SystemScreen))
        val running = launch { flow.explanationAccepted() }
        runCurrent()
        assertEquals(PermissionFlowState.Requesting(RequestSurface.SystemScreen), flow.state.value)
        gate.complete(Unit)
        running.join()
        assertEquals(PermissionFlowState.Granted, flow.state.value)
        assertEquals(2, controller.requestCount)
    }

    @Test
    fun `T8 accepting a settings moment opens the app page and waits`() = runTest {
        controller.status = PermissionStatus.PermanentlyDenied
        assertEquals(away(ExplanationMoment.SettingsOnly), at(settingsOnly).explanationAccepted())
        assertEquals(1, controller.openedSettings.size)

        controller.settingsAvailable = false
        assertEquals(ended(NotGrantedReason.SettingsUnavailable), at(settingsOnly).explanationAccepted())
    }

    @Test
    fun `T8 the trip of a still missing moment is the moment it is about`() = runTest {
        controller.status = PermissionStatus.PermanentlyDenied
        val again = asked(
            ExplanationMoment.StillMissingAfterSettings(ExplanationMoment.SettingsOnly),
            ExplanationNext.AppSettings,
        )

        assertEquals(away(ExplanationMoment.SettingsOnly), at(again).explanationAccepted())
    }

    @Test
    fun `T9 accepting a service moment opens the service screen and waits`() = runTest {
        controller.status = PermissionStatus.Granted
        controller.availability = serviceOff
        val question = asked(serviceMoment, ExplanationNext.ServiceSettings)

        assertEquals(away(serviceMoment), at(question).explanationAccepted())
        assertEquals(listOf(DeviceService.Location), controller.openedServiceSettings.toList())

        controller.serviceSettingsAvailable = false
        assertEquals(ended(NotGrantedReason.SettingsUnavailable), at(question).explanationAccepted())
        assertEquals(0, controller.openedSettings.size)
    }

    @Test
    fun `T10 accepting an informational moment ends at the fact`() = runTest {
        controller.status = PermissionStatus.Restricted
        assertEquals(
            ended(NotGrantedReason.Restricted),
            at(asked(ExplanationMoment.Restricted, ExplanationNext.None)).explanationAccepted(),
        )
        controller.status = PermissionStatus.Granted
        controller.availability = PermissionAvailability.HardwareAbsent
        assertEquals(
            ended(NotGrantedReason.HardwareAbsent),
            at(asked(ExplanationMoment.HardwareAbsent, ExplanationNext.None)).explanationAccepted(),
        )
        controller.availability = PermissionAvailability.ServiceDisabled(DeviceService.Location, canOpenSettings = false)
        assertEquals(
            ended(NotGrantedReason.ServiceDisabled(DeviceService.Location)),
            at(asked(serviceMoment, ExplanationNext.None)).explanationAccepted(),
        )
    }

    @Test
    fun `T11 declining ends the flow without reading the platform`() {
        val partial = asked(ExplanationMoment.PartialGrant, ExplanationNext.AppSettings)
        val cases = mapOf(
            settingsOnly to ended(NotGrantedReason.Declined(ExplanationMoment.SettingsOnly)),
            beforeFirst to ended(NotGrantedReason.Declined(ExplanationMoment.BeforeFirstRequest)),
            asked(serviceMoment, ExplanationNext.ServiceSettings) to
                ended(NotGrantedReason.Declined(serviceMoment)),
            asked(serviceMoment, ExplanationNext.None) to
                ended(NotGrantedReason.ServiceDisabled(DeviceService.Location)),
            asked(ExplanationMoment.Restricted, ExplanationNext.None) to ended(NotGrantedReason.Restricted),
            asked(ExplanationMoment.HardwareAbsent, ExplanationNext.None) to ended(NotGrantedReason.HardwareAbsent),
            partial to PermissionFlowState.Limited,
            asked(
                ExplanationMoment.StillMissingAfterSettings(ExplanationMoment.PartialGrant),
                ExplanationNext.AppSettings,
            ) to PermissionFlowState.Limited,
        )
        cases.forEach { (question, expected) ->
            assertEquals(expected, at(question).explanationDeclined(), "$question")
        }
        assertEquals(ended(NotGrantedReason.PartialOnly), at(partial, full = true).explanationDeclined())
        assertEquals(0, controller.checkCount)
    }

    @Test
    fun `T12 a cancelled dialog request returns to idle`() = runTest {
        val flow = flow()

        requesting(flow).cancelAndJoin()

        assertEquals(PermissionFlowState.Idle, flow.state.value)
    }

    @Test
    fun `T13 a cancelled screen request stays a pending trip`() = runTest {
        controller.surface = RequestSurface.SystemScreen
        val flow = flow(ExplanationPolicy(beforeSettingsScreen = false))

        requesting(flow).cancelAndJoin()

        assertEquals(away(ExplanationMoment.BeforeSettingsScreen), flow.state.value)
    }

    @Test
    fun `T14 the same obstacle after a trip is still missing`() = runTest {
        controller.status = PermissionStatus.PermanentlyDenied
        val trip = ExplanationMoment.SettingsOnly
        assertEquals(
            ended(NotGrantedReason.StillMissingAfterSettings(trip)),
            at(away(trip), ExplanationPolicy()).refresh(),
        )
        assertEquals(
            asked(ExplanationMoment.StillMissingAfterSettings(trip), ExplanationNext.AppSettings),
            at(away(trip)).refresh(),
        )

        controller.status = PermissionStatus.Limited
        controller.surface = RequestSurface.None
        val partialTrip = ExplanationMoment.PartialGrant
        val partial = away(partialTrip)
        assertEquals(PermissionFlowState.Limited, at(partial, ExplanationPolicy(partialGrant = true)).refresh())
        assertEquals(
            ended(NotGrantedReason.StillMissingAfterSettings(partialTrip)),
            at(partial, ExplanationPolicy(partialGrant = true), full = true).refresh(),
        )
        assertEquals(
            asked(ExplanationMoment.StillMissingAfterSettings(partialTrip), ExplanationNext.AppSettings),
            at(partial).refresh(),
        )
    }

    @Test
    fun `T15 a trip that changed the answer publishes it`() = runTest {
        controller.status = PermissionStatus.Granted
        assertEquals(PermissionFlowState.Granted, at(away(ExplanationMoment.SettingsOnly)).refresh())

        controller.status = PermissionStatus.Unavailable
        assertEquals(ended(NotGrantedReason.Unavailable), at(away(ExplanationMoment.SettingsOnly)).refresh())
    }

    @Test
    fun `T16 a trip that moved the obstacle asks the new question`() = runTest {
        controller.status = PermissionStatus.PermanentlyDenied

        assertEquals(settingsOnly, at(away(serviceMoment)).refresh())
    }

    @Test
    fun `T17 refresh after a trip never asks the system`() = runTest {
        controller.status = PermissionStatus.NotDetermined

        assertEquals(PermissionFlowState.Idle, at(away(serviceMoment), ExplanationPolicy()).refresh())
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `T18 refresh leaves an explanation that still stands`() = runTest {
        controller.status = PermissionStatus.PermanentlyDenied
        assertEquals(settingsOnly, at(settingsOnly).refresh())

        val again = asked(
            ExplanationMoment.StillMissingAfterSettings(ExplanationMoment.SettingsOnly),
            ExplanationNext.AppSettings,
        )
        assertEquals(again, at(again).refresh())

        // Still missing outlives a policy that would by now ask the system directly.
        controller.status = PermissionStatus.NotDetermined
        controller.surface = RequestSurface.SystemScreen
        val screen = asked(
            ExplanationMoment.StillMissingAfterSettings(ExplanationMoment.BeforeSettingsScreen),
            ExplanationNext.SystemScreen,
        )
        assertEquals(screen, at(screen, ExplanationPolicy(beforeSettingsScreen = false)).refresh())
    }

    @Test
    fun `T19 refresh replaces an explanation that no longer stands`() = runTest {
        controller.status = PermissionStatus.Granted

        assertEquals(PermissionFlowState.Granted, at(settingsOnly).refresh())
    }

    @Test
    fun `T20 refresh drops an explanation when only asking is left`() = runTest {
        controller.status = PermissionStatus.NotDetermined

        assertEquals(PermissionFlowState.Idle, at(settingsOnly, ExplanationPolicy()).refresh())
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `T21 an idle flow picks up a usable grant`() = runTest {
        controller.status = PermissionStatus.Granted
        assertEquals(PermissionFlowState.Granted, flow().refresh())

        controller.status = PermissionStatus.Limited
        assertEquals(PermissionFlowState.Limited, flow().refresh())
        assertEquals(ended(NotGrantedReason.PartialOnly), flow(requiresFullAccess = true).refresh())
        // An idle flow and a granted one say the same about the same grant.
        assertEquals(PermissionFlowState.Limited, flow(everyStop).refresh())
    }

    @Test
    fun `T22 an idle flow stays idle otherwise`() = runTest {
        listOf(
            PermissionStatus.PermanentlyDenied,
            PermissionStatus.Restricted,
            PermissionStatus.Unavailable,
            PermissionStatus.NotDetermined,
            PermissionStatus.Denied(explainFirst = true),
        ).forEach {
            controller.status = it
            assertEquals(PermissionFlowState.Idle, flow(everyStop).refresh(), "status=$it")
        }
        controller.status = PermissionStatus.Granted
        controller.availability = serviceOff
        assertEquals(PermissionFlowState.Idle, flow(everyStop).refresh())
    }

    @Test
    fun `T23 a granted or limited flow follows the current grant without explaining`() = runTest {
        controller.status = PermissionStatus.Limited
        assertEquals(PermissionFlowState.Limited, at(PermissionFlowState.Granted).refresh())
        assertEquals(ended(NotGrantedReason.PartialOnly), at(PermissionFlowState.Granted, full = true).refresh())
        controller.status = PermissionStatus.Granted
        assertEquals(PermissionFlowState.Granted, at(PermissionFlowState.Limited).refresh())
    }

    @Test
    fun `T24 a grant that is gone or blocked returns to idle`() = runTest {
        controller.status = PermissionStatus.PermanentlyDenied
        assertEquals(PermissionFlowState.Idle, at(PermissionFlowState.Granted).refresh())

        controller.status = PermissionStatus.Granted
        controller.availability = serviceOff
        assertEquals(PermissionFlowState.Idle, at(PermissionFlowState.Limited).refresh())
    }

    @Test
    fun `T25 a flow that ended follows a grant made elsewhere`() = runTest {
        val declined = ended(NotGrantedReason.Declined(ExplanationMoment.SettingsOnly))
        controller.status = PermissionStatus.Granted
        assertEquals(PermissionFlowState.Granted, at(declined).refresh())

        controller.status = PermissionStatus.Limited
        assertEquals(PermissionFlowState.Limited, at(declined).refresh())
        assertEquals(
            ended(NotGrantedReason.PartialOnly),
            at(ended(NotGrantedReason.PartialOnly), full = true).refresh(),
        )
    }

    @Test
    fun `T26 the user decision stands otherwise`() = runTest {
        val declined = ended(NotGrantedReason.Declined(ExplanationMoment.SettingsOnly))
        controller.status = PermissionStatus.PermanentlyDenied
        assertEquals(declined, at(declined).refresh())

        controller.status = PermissionStatus.Limited
        assertEquals(declined, at(declined, full = true).refresh())

        controller.status = PermissionStatus.Granted
        controller.availability = serviceOff
        assertEquals(declined, at(declined).refresh())
    }

    @Test
    fun `T26 a factual ending is dropped once the fact is gone`() = runTest {
        val serviceEnd = ended(NotGrantedReason.ServiceDisabled(DeviceService.Location))
        val facts = listOf(
            serviceEnd,
            ended(NotGrantedReason.Restricted),
            ended(NotGrantedReason.HardwareAbsent),
            ended(NotGrantedReason.Unavailable),
        )
        controller.status = PermissionStatus.NotDetermined
        facts.forEach { assertEquals(PermissionFlowState.Idle, at(it).refresh(), "$it") }
        assertEquals(0, controller.requestCount)

        controller.availability = serviceOff
        assertEquals(serviceEnd, at(serviceEnd).refresh())
        controller.availability = PermissionAvailability.HardwareAbsent
        assertEquals(ended(NotGrantedReason.HardwareAbsent), at(ended(NotGrantedReason.HardwareAbsent)).refresh())
        controller.availability = PermissionAvailability.Available
        listOf(
            PermissionStatus.Restricted to NotGrantedReason.Restricted,
            PermissionStatus.Unavailable to NotGrantedReason.Unavailable,
        ).forEach { (status, reason) ->
            controller.status = status
            assertEquals(ended(reason), at(ended(reason)).refresh())
        }
    }

    @Test
    fun `T2 start keeps a still missing question that still stands`() = runTest {
        controller.status = PermissionStatus.PermanentlyDenied
        val again = asked(
            ExplanationMoment.StillMissingAfterSettings(ExplanationMoment.SettingsOnly),
            ExplanationNext.AppSettings,
        )

        assertEquals(again, at(again).start())
    }

    @Test
    fun `T27 reset returns to idle from any state but requesting`() {
        listOf(
            PermissionFlowState.Granted,
            settingsOnly,
            away(serviceMoment),
            ended(NotGrantedReason.Unavailable),
        ).forEach { assertEquals(PermissionFlowState.Idle, at(it).reset(), "$it") }
    }

    @Test
    fun `T28 restore publishes the saved state into an idle flow`() {
        assertEquals(settingsOnly, flow().restore(settingsOnly))
        assertEquals(
            PermissionFlowState.Idle,
            flow().restore(PermissionFlowState.Requesting(RequestSurface.SystemDialog)),
        )
        assertEquals(
            away(ExplanationMoment.BeforeSettingsScreen),
            flow().restore(PermissionFlowState.Requesting(RequestSurface.SystemScreen)),
        )
        assertEquals(0, controller.checkCount)
    }

    @Test
    fun `T29 restore does nothing to a flow that is not idle`() {
        assertEquals(settingsOnly, at(settingsOnly).restore(PermissionFlowState.Granted))
    }

    @Test
    fun `T30 a cancelled or failing read changes nothing`() = runTest {
        val flow = at(settingsOnly)
        controller.whileReadingAvailability = { awaitCancellation() }
        val calls: List<suspend CoroutineScope.() -> Unit> =
            listOf({ flow.start() }, { flow.refresh() }, { flow.explanationAccepted() })

        calls.forEach { call ->
            val running = launch(block = call)
            runCurrent()
            running.cancelAndJoin()
            assertEquals(settingsOnly, flow.state.value)
        }
        controller.whileReadingAvailability = null
        controller.whileChecking = { throw IllegalStateException("the platform failed") }
        assertFailsWith<IllegalStateException> { flow.refresh() }
        assertEquals(settingsOnly, flow.state.value)
    }

    // --- The answer to a system request ---------------------------------------------------------

    @Test
    fun `a usable answer still meets a service that is off`() = runTest {
        controller.availability = serviceOff

        assertEquals(
            asked(serviceMoment, ExplanationNext.ServiceSettings),
            flow(ExplanationPolicy(serviceDisabled = AvailabilityHandling.Explain)).start(),
        )

        controller.status = PermissionStatus.NotDetermined
        assertEquals(
            ended(NotGrantedReason.ServiceDisabled(DeviceService.Location)),
            flow(ExplanationPolicy(serviceDisabled = AvailabilityHandling.End)).start(),
        )
    }

    @Test
    fun `a limited answer comes to rest without an explanation`() = runTest {
        controller.requestOutcome = PermissionStatus.Limited
        assertEquals(PermissionFlowState.Limited, flow(ExplanationPolicy(partialGrant = true)).start())

        controller.status = PermissionStatus.NotDetermined
        assertEquals(
            ended(NotGrantedReason.PartialOnly),
            flow(ExplanationPolicy(partialGrant = true), requiresFullAccess = true).start(),
        )
    }

    @Test
    fun `a refused system screen is still missing`() = runTest {
        controller.surface = RequestSurface.SystemScreen
        controller.requestOutcome = PermissionStatus.Denied(explainFirst = true)
        val trip = ExplanationMoment.BeforeSettingsScreen

        assertEquals(
            ended(NotGrantedReason.StillMissingAfterSettings(trip)),
            flow(ExplanationPolicy(beforeSettingsScreen = false)).start(),
        )
        controller.status = PermissionStatus.NotDetermined
        assertEquals(
            asked(ExplanationMoment.StillMissingAfterSettings(trip), ExplanationNext.SystemScreen),
            flow(ExplanationPolicy(beforeSettingsScreen = false, stillMissingAfterSettings = true)).start(),
        )
    }

    @Test
    fun `a permanently denied answer finds a service that is off`() = runTest {
        controller.availability = serviceOff
        controller.status = PermissionStatus.NotDetermined
        controller.requestOutcome = PermissionStatus.PermanentlyDenied

        assertEquals(
            asked(serviceMoment, ExplanationNext.ServiceSettings),
            flow(ExplanationPolicy(serviceDisabled = AvailabilityHandling.Explain)).start(),
        )
        controller.status = PermissionStatus.NotDetermined
        assertEquals(settingsOnly, flow().start())
    }

    @Test
    fun `a never asked location with the services off is explained as the service without asking`() = runTest {
        controller.availability = PermissionAvailability.ServiceDisabled(
            DeviceService.Location, canOpenSettings = true, readsAsRefusal = true,
        )
        controller.status = PermissionStatus.NotDetermined

        assertEquals(asked(serviceMoment, ExplanationNext.ServiceSettings), flow().start())
        assertEquals(
            ended(NotGrantedReason.ServiceDisabled(DeviceService.Location)),
            flow(ExplanationPolicy(settingsOnly = false)).start(),
        )
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `a permanently denied or restricted answer is decided as that obstacle`() = runTest {
        controller.requestOutcome = PermissionStatus.PermanentlyDenied
        assertEquals(
            ended(NotGrantedReason.PermanentlyDenied),
            flow(ExplanationPolicy(settingsOnly = false)).start(),
        )
        controller.status = PermissionStatus.NotDetermined
        controller.requestOutcome = PermissionStatus.Restricted
        assertEquals(
            asked(ExplanationMoment.Restricted, ExplanationNext.None),
            flow(ExplanationPolicy(restricted = true)).start(),
        )
    }
}
