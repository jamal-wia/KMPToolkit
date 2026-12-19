package io.github.jamal_wia.kmptoolkit.permission

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlinx.coroutines.test.runTest

/** The two pure halves of the flow, one assertion per row of the classification and decision tables. */
class PermissionRequestFlowDecisionTest {

    private val off = PermissionAvailability.ServiceDisabled(DeviceService.Location, canOpenSettings = true)
    private val checking = ExplanationPolicy(
        serviceDisabled = AvailabilityHandling.Explain,
        hardwareAbsent = AvailabilityHandling.Explain,
    )

    private fun obstacle(
        status: PermissionStatus,
        availability: PermissionAvailability = PermissionAvailability.Available,
        surface: RequestSurface = RequestSurface.SystemDialog,
        policy: ExplanationPolicy = checking,
    ): Obstacle = classify(status, availability, surface, policy)

    @Test
    fun `classification follows the order of the table`() {
        val absent = PermissionAvailability.HardwareAbsent
        assertEquals(Obstacle.Unavailable, obstacle(PermissionStatus.Unavailable, absent))
        assertEquals(Obstacle.Hardware, obstacle(PermissionStatus.Restricted, absent))
        assertEquals(Obstacle.Hardware, obstacle(PermissionStatus.Granted, absent))
        assertEquals(Obstacle.Restricted, obstacle(PermissionStatus.Restricted, off))
        val service = Obstacle.Service(DeviceService.Location, canOpenSettings = true)
        listOf(PermissionStatus.Granted, PermissionStatus.Limited, PermissionStatus.PermanentlyDenied).forEach {
            assertEquals(service, obstacle(it, off), "status=$it")
        }
        // A promptable status is asked first: the service is looked at after a usable answer.
        assertEquals(Obstacle.FirstRequest, obstacle(PermissionStatus.NotDetermined, off))
        assertEquals(Obstacle.Refused(advised = true), obstacle(PermissionStatus.Denied(explainFirst = true), off))
        assertEquals(Obstacle.Usable, obstacle(PermissionStatus.Granted))
        assertEquals(
            Obstacle.Partial(RequestSurface.None),
            obstacle(PermissionStatus.Limited, surface = RequestSurface.None),
        )
        assertEquals(Obstacle.SettingsOnly, obstacle(PermissionStatus.PermanentlyDenied))
        listOf(PermissionStatus.NotDetermined, PermissionStatus.Denied()).forEach {
            assertEquals(Obstacle.SettingsOnly, obstacle(it, surface = RequestSurface.None), "status=$it")
            assertEquals(Obstacle.SettingsScreen, obstacle(it, surface = RequestSurface.SystemScreen), "status=$it")
        }
        assertEquals(Obstacle.FirstRequest, obstacle(PermissionStatus.NotDetermined))
        assertEquals(Obstacle.Refused(advised = false), obstacle(PermissionStatus.Denied()))
    }

    @Test
    fun `an ignored availability is classified as if it were available`() {
        val ignoring = ExplanationPolicy(
            serviceDisabled = AvailabilityHandling.Ignore,
            hardwareAbsent = AvailabilityHandling.Ignore,
        )
        assertEquals(Obstacle.Usable, obstacle(PermissionStatus.Granted, off, policy = ignoring))
        assertEquals(
            Obstacle.Usable,
            obstacle(PermissionStatus.Granted, PermissionAvailability.HardwareAbsent, policy = ignoring),
        )
        assertEquals(Obstacle.SettingsOnly, obstacle(PermissionStatus.PermanentlyDenied, off, policy = ignoring))
    }

    @Test
    fun `a refusal produced by the switched-off service is never ignored`() {
        val refusing = PermissionAvailability.ServiceDisabled(
            DeviceService.Location, canOpenSettings = true, readsAsRefusal = true,
        )
        val service = Obstacle.Service(DeviceService.Location, canOpenSettings = true)
        val ignoring = ExplanationPolicy()

        assertEquals(service, obstacle(PermissionStatus.PermanentlyDenied, refusing, policy = ignoring))
        // Ignored as before where the grant is not refused, or the refusal is not the service's doing.
        assertEquals(Obstacle.Usable, obstacle(PermissionStatus.Granted, refusing, policy = ignoring))
        // The platform cannot grant while the service is off, so there is nothing to ask either.
        assertEquals(service, obstacle(PermissionStatus.NotDetermined, refusing, policy = ignoring))
        assertEquals(service, obstacle(PermissionStatus.Denied(explainFirst = true), refusing, policy = ignoring))
        assertEquals(Obstacle.SettingsOnly, obstacle(PermissionStatus.PermanentlyDenied, off, policy = ignoring))

        assertEquals(
            Decision.Show(
                PermissionFlowState.AwaitingExplanation(
                    ExplanationMoment.ServiceDisabled(DeviceService.Location), ExplanationNext.ServiceSettings,
                ),
            ),
            decide(service, ignoring, requiresFullAccess = false),
        )
        assertEquals(
            Decision.Show(
                PermissionFlowState.NotGranted(NotGrantedReason.ServiceDisabled(DeviceService.Location)),
            ),
            decide(service, ignoring.copy(settingsOnly = false), requiresFullAccess = false),
        )
    }

    private fun stop(moment: ExplanationMoment, next: ExplanationNext): Decision =
        Decision.Show(PermissionFlowState.AwaitingExplanation(moment, next))

    private fun end(reason: NotGrantedReason): Decision = Decision.Show(PermissionFlowState.NotGranted(reason))

    private fun assertDecides(
        expected: Decision,
        obstacle: Obstacle,
        policy: ExplanationPolicy,
        requiresFullAccess: Boolean,
    ) {
        assertEquals(expected, decide(obstacle, policy, requiresFullAccess), "$obstacle $policy full=$requiresFullAccess")
    }

    @Test
    fun `every decision row`() {
        val all = ExplanationPolicy(
            beforeFirstRequest = true,
            partialGrant = true,
            restricted = true,
            serviceDisabled = AvailabilityHandling.Explain,
            hardwareAbsent = AvailabilityHandling.Explain,
        )
        val ending = ExplanationPolicy(
            settingsOnly = false,
            beforeSettingsScreen = false,
            serviceDisabled = AvailabilityHandling.End,
            hardwareAbsent = AvailabilityHandling.End,
        )
        val nothing = ExplanationNext.None

        for (full in listOf(false, true)) {
            assertDecides(end(NotGrantedReason.Unavailable), Obstacle.Unavailable, all, full)
            assertDecides(Decision.Show(PermissionFlowState.Granted), Obstacle.Usable, all, full)

            assertDecides(stop(ExplanationMoment.HardwareAbsent, nothing), Obstacle.Hardware, all, full)
            assertDecides(end(NotGrantedReason.HardwareAbsent), Obstacle.Hardware, ending, full)

            assertDecides(stop(ExplanationMoment.Restricted, nothing), Obstacle.Restricted, all, full)
            assertDecides(end(NotGrantedReason.Restricted), Obstacle.Restricted, ending, full)

            val bluetooth = DeviceService.Bluetooth
            val openable = Obstacle.Service(bluetooth, canOpenSettings = true)
            assertDecides(
                stop(ExplanationMoment.ServiceDisabled(bluetooth), ExplanationNext.ServiceSettings),
                openable, all, full,
            )
            assertDecides(
                stop(ExplanationMoment.ServiceDisabled(bluetooth), nothing),
                Obstacle.Service(bluetooth, canOpenSettings = false), all, full,
            )
            assertDecides(end(NotGrantedReason.ServiceDisabled(bluetooth)), openable, ending, full)

            val upgradable = Obstacle.Partial(RequestSurface.SystemDialog)
            assertDecides(
                stop(ExplanationMoment.PartialGrant, ExplanationNext.SystemDialog), upgradable, all, full,
            )
            for (surface in listOf(RequestSurface.None, RequestSurface.SystemScreen)) {
                assertDecides(
                    stop(ExplanationMoment.PartialGrant, ExplanationNext.AppSettings),
                    Obstacle.Partial(surface), all, full,
                )
            }
            assertDecides(Decision.Show(partialOutcome(full)), upgradable, ending, full)

            assertDecides(
                stop(ExplanationMoment.SettingsOnly, ExplanationNext.AppSettings), Obstacle.SettingsOnly, all, full,
            )
            assertDecides(end(NotGrantedReason.PermanentlyDenied), Obstacle.SettingsOnly, ending, full)

            assertDecides(
                stop(ExplanationMoment.BeforeSettingsScreen, ExplanationNext.SystemScreen),
                Obstacle.SettingsScreen, all, full,
            )
            assertDecides(Decision.Prompt(RequestSurface.SystemScreen), Obstacle.SettingsScreen, ending, full)

            assertDecides(
                stop(ExplanationMoment.BeforeFirstRequest, ExplanationNext.SystemDialog),
                Obstacle.FirstRequest, all, full,
            )
            assertDecides(Decision.Prompt(RequestSurface.SystemDialog), Obstacle.FirstRequest, ending, full)

            val refusalStop = stop(ExplanationMoment.AfterRefusal, ExplanationNext.SystemDialog)
            val ask = Decision.Prompt(RequestSurface.SystemDialog)
            val always = ExplanationPolicy(afterRefusal = AfterRefusalExplanation.Always)
            val never = ExplanationPolicy(afterRefusal = AfterRefusalExplanation.Never)
            for (advised in listOf(false, true)) {
                val refused = Obstacle.Refused(advised)
                assertDecides(refusalStop, refused, always, full)
                assertDecides(ask, refused, never, full)
                assertDecides(if (advised) refusalStop else ask, refused, ExplanationPolicy(), full)
            }
        }
        assertEquals(PermissionFlowState.Limited, partialOutcome(requiresFullAccess = false))
        assertEquals(
            PermissionFlowState.NotGranted(NotGrantedReason.PartialOnly),
            partialOutcome(requiresFullAccess = true),
        )
    }

    @Test
    fun `a policy is a value and copy replaces only what it is given`() {
        val policy = ExplanationPolicy(beforeFirstRequest = true, serviceDisabled = AvailabilityHandling.End)

        assertEquals(policy, policy.copy())
        assertEquals(policy.hashCode(), policy.copy().hashCode())
        val changed: List<ExplanationPolicy> = listOf(
            policy.copy(beforeFirstRequest = false),
            policy.copy(afterRefusal = AfterRefusalExplanation.Never),
            policy.copy(settingsOnly = false),
            policy.copy(stillMissingAfterSettings = true),
            policy.copy(beforeSettingsScreen = false),
            policy.copy(partialGrant = true),
            policy.copy(restricted = true),
            policy.copy(serviceDisabled = AvailabilityHandling.Explain),
            policy.copy(hardwareAbsent = AvailabilityHandling.Ignore),
        )
        changed.forEach { assertNotEquals(policy, it) }
        assertEquals(changed.size, changed.toSet().size)
        assertEquals(policy, changed[0].copy(beforeFirstRequest = true))
    }

    @Test
    fun `the default policy stops where 7 x stopped`() = runTest {
        val expected: Map<PermissionStatus, PermissionFlowState> = mapOf(
            PermissionStatus.Granted to PermissionFlowState.Granted,
            PermissionStatus.Limited to PermissionFlowState.Limited,
            PermissionStatus.PermanentlyDenied to PermissionFlowState.AwaitingExplanation(
                ExplanationMoment.SettingsOnly, ExplanationNext.AppSettings,
            ),
            PermissionStatus.Restricted to PermissionFlowState.NotGranted(NotGrantedReason.Restricted),
            PermissionStatus.Unavailable to PermissionFlowState.NotGranted(NotGrantedReason.Unavailable),
            PermissionStatus.Denied(explainFirst = true) to PermissionFlowState.AwaitingExplanation(
                ExplanationMoment.AfterRefusal, ExplanationNext.SystemDialog,
            ),
            // These two ask at once; the scripted answer is a grant.
            PermissionStatus.Denied(explainFirst = false) to PermissionFlowState.Granted,
            PermissionStatus.NotDetermined to PermissionFlowState.Granted,
        )
        expected.forEach { (status, state) ->
            val controller = ScriptedPermissionController(status = status)
            // A service that is off changes nothing under the default policy.
            controller.availability = off

            assertEquals(state, PermissionRequestFlow(CommonPermission.Camera, controller).start(), "status=$status")
        }
    }
}
