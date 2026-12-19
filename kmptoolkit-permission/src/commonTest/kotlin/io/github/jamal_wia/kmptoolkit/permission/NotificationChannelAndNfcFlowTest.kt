package io.github.jamal_wia.kmptoolkit.permission

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlinx.coroutines.test.runTest

/** The flow over a switched-off notification channel and switched-off NFC, and the two entries themselves. */
class NotificationChannelAndNfcFlowTest {

    private val orders = CommonPermission.NotificationChannel("orders")
    private val controller = ScriptedPermissionController(status = PermissionStatus.Granted)

    private val channelOff = PermissionAvailability.NotificationChannelDisabled(groupBlocked = false)
    private val groupOff = PermissionAvailability.NotificationChannelDisabled(groupBlocked = true)
    private val nfcOff = PermissionAvailability.ServiceDisabled(DeviceService.Nfc, canOpenSettings = true)

    private fun channelPolicy(handling: AvailabilityHandling) =
        ExplanationPolicy(notificationChannelDisabled = handling)

    private fun channelFlow(handling: AvailabilityHandling = AvailabilityHandling.Explain, full: Boolean = false) =
        PermissionRequestFlow(orders, controller, channelPolicy(handling), full)

    private fun nfcFlow(policy: ExplanationPolicy = ExplanationPolicy(serviceDisabled = AvailabilityHandling.Explain)) =
        PermissionRequestFlow(CommonPermission.Nfc, controller, policy)

    private fun asked(groupBlocked: Boolean) = PermissionFlowState.AwaitingExplanation(
        ExplanationMoment.NotificationChannelDisabled(groupBlocked),
        ExplanationNext.AppSettings,
    )

    @Test
    fun `the channel row needs a usable grant and a policy that looks`() {
        val usable: List<PermissionStatus> = listOf(PermissionStatus.Granted, PermissionStatus.Limited)
        val missing: List<PermissionStatus> = listOf(
            PermissionStatus.NotDetermined,
            PermissionStatus.Denied(explainFirst = true),
            PermissionStatus.PermanentlyDenied,
            PermissionStatus.Restricted,
            PermissionStatus.Unavailable,
        )
        for (handling in AvailabilityHandling.entries) {
            for (blocked in listOf(false, true)) {
                val off = PermissionAvailability.NotificationChannelDisabled(blocked)
                for (status in usable + missing) {
                    val surface: RequestSurface = RequestSurface.SystemDialog
                    val obstacle: Obstacle = classify(status, off, surface, channelPolicy(handling))
                    val plain: Obstacle =
                        classify(status, PermissionAvailability.Available, surface, channelPolicy(handling))
                    val expected: Obstacle =
                        if (status in usable && handling != AvailabilityHandling.Ignore) {
                            Obstacle.Channel(blocked)
                        } else {
                            plain
                        }
                    assertEquals(expected, obstacle, "$handling $status groupBlocked=$blocked")
                }
            }
        }
    }

    @Test
    fun `by default only the grant counts`() = runTest {
        controller.availability = channelOff
        assertEquals(PermissionFlowState.Granted, PermissionRequestFlow(orders, controller).start())

        controller.availability = nfcOff
        assertEquals(PermissionFlowState.Granted, PermissionRequestFlow(CommonPermission.Nfc, controller).start())
    }

    @Test
    fun `a switched off channel explains or ends as the policy says`() = runTest {
        for (blocked in listOf(false, true)) {
            controller.availability = PermissionAvailability.NotificationChannelDisabled(blocked)
            assertEquals(asked(blocked), channelFlow().start())
            assertEquals(
                PermissionFlowState.NotGranted(NotGrantedReason.NotificationChannelDisabled(blocked)),
                channelFlow(AvailabilityHandling.End).start(),
            )
        }
        assertEquals(0, controller.requestCount)
    }

    @Test
    fun `declining the channel moment is a decline even with a limited grant`() = runTest {
        controller.availability = channelOff
        for (status in listOf(PermissionStatus.Granted, PermissionStatus.Limited)) {
            controller.status = status
            val flow = channelFlow(full = true)
            flow.start()

            assertEquals(
                PermissionFlowState.NotGranted(
                    NotGrantedReason.Declined(ExplanationMoment.NotificationChannelDisabled(false)),
                ),
                flow.explanationDeclined(),
            )
        }
    }

    @Test
    fun `the channel is checked after the grant was asked for`() = runTest {
        controller.status = PermissionStatus.NotDetermined
        controller.availability = channelOff

        assertEquals(asked(false), channelFlow().start())
        assertEquals(1, controller.requestCount)
    }

    @Test
    fun `a settings only trip with the channel also off comes back to the channel moment`() = runTest {
        controller.status = PermissionStatus.PermanentlyDenied
        controller.availability = channelOff
        val flow = channelFlow()
        assertEquals(
            PermissionFlowState.AwaitingExplanation(ExplanationMoment.SettingsOnly, ExplanationNext.AppSettings),
            flow.start(),
        )
        flow.explanationAccepted()

        controller.status = PermissionStatus.Granted

        assertEquals(asked(false), flow.refresh())
    }

    @Test
    fun `accepting opens the permission's settings and a channel left off is still missing`() = runTest {
        controller.availability = channelOff
        val flow = channelFlow()
        flow.start()

        assertEquals(
            PermissionFlowState.AwaitingReturnFromSettings(ExplanationMoment.NotificationChannelDisabled(false)),
            flow.explanationAccepted(),
        )
        assertEquals(listOf<Permission>(orders), controller.openedSettings)
        assertEquals(
            PermissionFlowState.NotGranted(
                NotGrantedReason.StillMissingAfterSettings(ExplanationMoment.NotificationChannelDisabled(false)),
            ),
            flow.refresh(),
        )
    }

    @Test
    fun `a group switched on with the channel still off is a new moment`() = runTest {
        controller.availability = groupOff
        val flow = channelFlow()
        flow.start()
        flow.explanationAccepted()

        controller.availability = channelOff

        assertEquals(asked(false), flow.refresh())
    }

    @Test
    fun `a channel switched on ends the trip at the grant`() = runTest {
        controller.availability = channelOff
        val flow = channelFlow()
        flow.start()
        flow.explanationAccepted()

        controller.availability = PermissionAvailability.Available

        assertEquals(PermissionFlowState.Granted, flow.refresh())
    }

    @Test
    fun `refresh drops an ended channel flow once the fact is gone`() = runTest {
        controller.availability = groupOff
        val flow = channelFlow(AvailabilityHandling.End)
        val ended: PermissionFlowState = flow.start()
        assertEquals(ended, flow.refresh())

        controller.availability = channelOff
        assertEquals(PermissionFlowState.Idle, flow.refresh())
        controller.availability = PermissionAvailability.Available
        assertEquals(PermissionFlowState.Granted, flow.refresh())
    }

    @Test
    fun `NFC off goes through the service policy`() = runTest {
        controller.availability = nfcOff
        val moment = ExplanationMoment.ServiceDisabled(DeviceService.Nfc)
        val flow = nfcFlow()

        assertEquals(
            PermissionFlowState.AwaitingExplanation(moment, ExplanationNext.ServiceSettings),
            flow.start(),
        )
        assertEquals(PermissionFlowState.AwaitingReturnFromSettings(moment), flow.explanationAccepted())
        assertEquals(listOf(DeviceService.Nfc), controller.openedServiceSettings)
        assertEquals(
            PermissionFlowState.NotGranted(NotGrantedReason.StillMissingAfterSettings(moment)),
            flow.refresh(),
        )
        assertEquals(
            PermissionFlowState.NotGranted(NotGrantedReason.ServiceDisabled(DeviceService.Nfc)),
            nfcFlow(ExplanationPolicy(serviceDisabled = AvailabilityHandling.End)).start(),
        )
    }

    @Test
    fun `no NFC reader ends the flow by default`() = runTest {
        controller.availability = PermissionAvailability.HardwareAbsent

        assertEquals(
            PermissionFlowState.NotGranted(NotGrantedReason.HardwareAbsent),
            PermissionRequestFlow(CommonPermission.Nfc, controller).start(),
        )
    }

    @Test
    fun `a channel value has the id of its channel and needs one`() {
        assertEquals("NOTIFICATIONS:orders", orders.id)
        assertEquals(orders, CommonPermission.NotificationChannel("orders"))
        assertNotEquals(orders.id, CommonPermission.NotificationChannel("chat").id)
        assertFailsWith<IllegalArgumentException> { CommonPermission.NotificationChannel(" ") }
        assertFailsWith<IllegalArgumentException> { CommonPermission.NotificationChannel("") }
        assertEquals("NFC", CommonPermission.Nfc.id)
    }

    @Test
    fun `the new saved strings are fixed`() {
        val pinned: Map<PermissionFlowState, String> = mapOf(
            asked(false) to "v1|explain|notificationChannelDisabled|appSettings",
            asked(true) to "v1|explain|notificationGroupDisabled|appSettings",
            PermissionFlowState.AwaitingReturnFromSettings(
                ExplanationMoment.ServiceDisabled(DeviceService.Nfc),
            ) to "v1|return|serviceDisabled:nfc",
            PermissionFlowState.NotGranted(NotGrantedReason.NotificationChannelDisabled(false)) to
                "v1|notGranted|notificationChannelDisabled",
            PermissionFlowState.NotGranted(NotGrantedReason.NotificationChannelDisabled(true)) to
                "v1|notGranted|notificationGroupDisabled",
            PermissionFlowState.NotGranted(NotGrantedReason.ServiceDisabled(DeviceService.Nfc)) to
                "v1|notGranted|serviceDisabled:nfc",
        )
        pinned.forEach { (state, text) ->
            assertEquals(text, state.toSavedString())
            assertEquals(state, PermissionFlowState.fromSavedString(text))
        }
    }
}
