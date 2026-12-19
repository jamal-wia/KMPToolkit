package io.github.jamal_wia.kmptoolkit.permission

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The saved form of a state. The literals are a compatibility promise: saved strings outlive app updates. */
class PermissionRequestFlowCodecTest {

    private val moments: List<ExplanationMoment> = listOf(
        ExplanationMoment.BeforeFirstRequest,
        ExplanationMoment.AfterRefusal,
        ExplanationMoment.SettingsOnly,
        ExplanationMoment.BeforeSettingsScreen,
        ExplanationMoment.PartialGrant,
        ExplanationMoment.Restricted,
        ExplanationMoment.HardwareAbsent,
        ExplanationMoment.NotificationChannelDisabled(groupBlocked = false),
        ExplanationMoment.NotificationChannelDisabled(groupBlocked = true),
    ) + DeviceService.entries.map { ExplanationMoment.ServiceDisabled(it) }

    private val allMoments: List<ExplanationMoment> =
        moments + moments.map { ExplanationMoment.StillMissingAfterSettings(it) }

    private val reasons: List<NotGrantedReason> = listOf(
        NotGrantedReason.RefusedInSystemUi,
        NotGrantedReason.PermanentlyDenied,
        NotGrantedReason.PartialOnly,
        NotGrantedReason.Restricted,
        NotGrantedReason.HardwareAbsent,
        NotGrantedReason.Unavailable,
        NotGrantedReason.SettingsUnavailable,
        NotGrantedReason.NotificationChannelDisabled(groupBlocked = false),
        NotGrantedReason.NotificationChannelDisabled(groupBlocked = true),
    ) + DeviceService.entries.map { NotGrantedReason.ServiceDisabled(it) } +
        allMoments.map { NotGrantedReason.Declined(it) } +
        allMoments.map { NotGrantedReason.StillMissingAfterSettings(it) }

    @Test
    fun `every resting and waiting state round-trips`() {
        val states: List<PermissionFlowState> =
            listOf(PermissionFlowState.Idle, PermissionFlowState.Granted, PermissionFlowState.Limited) +
                allMoments.flatMap { moment ->
                    ExplanationNext.entries.map { PermissionFlowState.AwaitingExplanation(moment, it) }
                } +
                allMoments.map { PermissionFlowState.AwaitingReturnFromSettings(it) } +
                reasons.map { PermissionFlowState.NotGranted(it) }

        states.forEach { state ->
            assertEquals(state, PermissionFlowState.fromSavedString(state.toSavedString()), state.toSavedString())
        }
        assertEquals(states.size, states.map { it.toSavedString() }.toSet().size, "two states share a string")
    }

    @Test
    fun `requesting saves as what outlives the process`() {
        fun saved(surface: RequestSurface) =
            PermissionFlowState.fromSavedString(PermissionFlowState.Requesting(surface).toSavedString())

        assertEquals(PermissionFlowState.Idle, saved(RequestSurface.SystemDialog))
        assertEquals(PermissionFlowState.Idle, saved(RequestSurface.None))
        assertEquals(
            PermissionFlowState.AwaitingReturnFromSettings(ExplanationMoment.BeforeSettingsScreen),
            saved(RequestSurface.SystemScreen),
        )
    }

    @Test
    fun `the v1 strings are fixed`() {
        val pinned: Map<PermissionFlowState, String> = mapOf(
            PermissionFlowState.Idle to "v1|idle",
            PermissionFlowState.Granted to "v1|granted",
            PermissionFlowState.Limited to "v1|limited",
            PermissionFlowState.AwaitingExplanation(
                ExplanationMoment.ServiceDisabled(DeviceService.Location), ExplanationNext.ServiceSettings,
            ) to "v1|explain|serviceDisabled:location|serviceSettings",
            PermissionFlowState.AwaitingExplanation(
                ExplanationMoment.StillMissingAfterSettings(ExplanationMoment.SettingsOnly),
                ExplanationNext.AppSettings,
            ) to "v1|explain|stillMissing:settingsOnly|appSettings",
            PermissionFlowState.AwaitingReturnFromSettings(ExplanationMoment.BeforeSettingsScreen) to
                "v1|return|beforeSettingsScreen",
            PermissionFlowState.NotGranted(NotGrantedReason.RefusedInSystemUi) to "v1|notGranted|refusedInSystemUi",
            PermissionFlowState.NotGranted(NotGrantedReason.Declined(ExplanationMoment.BeforeFirstRequest)) to
                "v1|notGranted|declined:beforeFirstRequest",
            PermissionFlowState.NotGranted(NotGrantedReason.ServiceDisabled(DeviceService.Bluetooth)) to
                "v1|notGranted|serviceDisabled:bluetooth",
        )
        pinned.forEach { (state, text) -> assertEquals(text, state.toSavedString()) }
    }

    @Test
    fun `garbage reads as null`() {
        listOf(
            "", "v1", "v1|", "idle", "v2|idle", "v1|idle|x", "v1|Idle", "v1|requesting", "v1|explain",
            "v1|explain|settingsOnly", "v1|explain|settingsOnly|later", "v1|explain|later|appSettings",
            "v1|return", "v1|return|", "v1|return|settingsOnly|x", "v1|return|serviceDisabled:wifi",
            "v1|return|stillMissing:", "v1|return|" + "stillMissing:".repeat(100_000) + "settingsOnly",
            "v1|notGranted", "v1|notGranted|declined:", "v1|notGranted|because",
        ).forEach { assertNull(PermissionFlowState.fromSavedString(it), it.take(80)) }
    }
}
