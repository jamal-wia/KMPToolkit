package io.github.jamal_wia.kmptoolkit.permission

// Format: "v1|<kind>[|<argument>[|<argument>]]". Saved strings outlive app updates: a token is never
// renamed or reused. Tokens are spelled out here rather than derived from class names for that reason.

private const val VERSION: String = "v1"
private const val SEPARATOR: Char = '|'
private const val STILL_MISSING_PREFIX: String = "stillMissing:"
private const val SERVICE_DISABLED_PREFIX: String = "serviceDisabled:"
private const val DECLINED_PREFIX: String = "declined:"
private const val CHANNEL_DISABLED: String = "notificationChannelDisabled"
private const val GROUP_DISABLED: String = "notificationGroupDisabled"

/** What is left of [state] once the process that drove it is gone. */
internal fun settledForSaving(state: PermissionFlowState): PermissionFlowState = when {
    state !is PermissionFlowState.Requesting -> state
    state.surface == RequestSurface.SystemScreen ->
        PermissionFlowState.AwaitingReturnFromSettings(ExplanationMoment.BeforeSettingsScreen)
    else -> PermissionFlowState.Idle
}

internal fun encodeFlowState(state: PermissionFlowState): String {
    val parts: List<String> = when (val saved: PermissionFlowState = settledForSaving(state)) {
        // Requesting never gets here: settledForSaving replaces it.
        is PermissionFlowState.Requesting, PermissionFlowState.Idle -> listOf("idle")
        PermissionFlowState.Granted -> listOf("granted")
        PermissionFlowState.Limited -> listOf("limited")
        is PermissionFlowState.AwaitingExplanation -> listOf("explain", encode(saved.moment), encode(saved.next))
        is PermissionFlowState.AwaitingReturnFromSettings -> listOf("return", encode(saved.trip))
        is PermissionFlowState.NotGranted -> listOf("notGranted", encode(saved.reason))
    }
    return (listOf(VERSION) + parts).joinToString(SEPARATOR.toString())
}

internal fun decodeFlowState(value: String): PermissionFlowState? {
    val parts: List<String> = value.split(SEPARATOR)
    if (parts.size < 2 || parts[0] != VERSION) return null
    val arguments: List<String> = parts.drop(2)
    return when (parts[1]) {
        "idle" -> PermissionFlowState.Idle.takeIf { arguments.isEmpty() }
        "granted" -> PermissionFlowState.Granted.takeIf { arguments.isEmpty() }
        "limited" -> PermissionFlowState.Limited.takeIf { arguments.isEmpty() }
        "explain" -> {
            if (arguments.size != 2) return null
            val moment: ExplanationMoment = decodeMoment(arguments[0]) ?: return null
            val next: ExplanationNext = ExplanationNext.entries.firstOrNull { encode(it) == arguments[1] } ?: return null
            PermissionFlowState.AwaitingExplanation(moment, next)
        }
        "return" -> arguments.singleOrNull()?.let(::decodeMoment)?.let(PermissionFlowState::AwaitingReturnFromSettings)
        "notGranted" -> arguments.singleOrNull()?.let(::decodeReason)?.let(PermissionFlowState::NotGranted)
        else -> null
    }
}

private fun encode(service: DeviceService): String = when (service) {
    DeviceService.Location -> "location"
    DeviceService.Bluetooth -> "bluetooth"
    DeviceService.Nfc -> "nfc"
}

private fun decodeService(token: String): DeviceService? = DeviceService.entries.firstOrNull { encode(it) == token }

private fun encode(next: ExplanationNext): String = when (next) {
    ExplanationNext.SystemDialog -> "systemDialog"
    ExplanationNext.SystemScreen -> "systemScreen"
    ExplanationNext.AppSettings -> "appSettings"
    ExplanationNext.ServiceSettings -> "serviceSettings"
    ExplanationNext.None -> "none"
}

private fun encode(moment: ExplanationMoment): String = when (moment) {
    ExplanationMoment.BeforeFirstRequest -> "beforeFirstRequest"
    ExplanationMoment.AfterRefusal -> "afterRefusal"
    ExplanationMoment.SettingsOnly -> "settingsOnly"
    is ExplanationMoment.StillMissingAfterSettings -> STILL_MISSING_PREFIX + encode(moment.trip)
    ExplanationMoment.BeforeSettingsScreen -> "beforeSettingsScreen"
    ExplanationMoment.PartialGrant -> "partialGrant"
    ExplanationMoment.Restricted -> "restricted"
    is ExplanationMoment.ServiceDisabled -> SERVICE_DISABLED_PREFIX + encode(moment.service)
    ExplanationMoment.HardwareAbsent -> "hardwareAbsent"
    is ExplanationMoment.NotificationChannelDisabled -> if (moment.groupBlocked) GROUP_DISABLED else CHANNEL_DISABLED
}

private fun decodeMoment(token: String): ExplanationMoment? {
    // A loop rather than recursion: a hostile string cannot exhaust the stack.
    var start = 0
    var wraps = 0
    while (token.startsWith(STILL_MISSING_PREFIX, start)) {
        start += STILL_MISSING_PREFIX.length
        wraps++
    }
    // The flow itself never nests; one level is all that toSavedString can be given by it.
    if (wraps > 1) return null
    val name: String = token.substring(start)
    val moment: ExplanationMoment = when {
        name == "beforeFirstRequest" -> ExplanationMoment.BeforeFirstRequest
        name == "afterRefusal" -> ExplanationMoment.AfterRefusal
        name == "settingsOnly" -> ExplanationMoment.SettingsOnly
        name == "beforeSettingsScreen" -> ExplanationMoment.BeforeSettingsScreen
        name == "partialGrant" -> ExplanationMoment.PartialGrant
        name == "restricted" -> ExplanationMoment.Restricted
        name == "hardwareAbsent" -> ExplanationMoment.HardwareAbsent
        name == CHANNEL_DISABLED -> ExplanationMoment.NotificationChannelDisabled(groupBlocked = false)
        name == GROUP_DISABLED -> ExplanationMoment.NotificationChannelDisabled(groupBlocked = true)
        name.startsWith(SERVICE_DISABLED_PREFIX) ->
            ExplanationMoment.ServiceDisabled(decodeService(name.removePrefix(SERVICE_DISABLED_PREFIX)) ?: return null)
        else -> return null
    }
    return if (wraps == 0) moment else ExplanationMoment.StillMissingAfterSettings(moment)
}

private fun encode(reason: NotGrantedReason): String = when (reason) {
    NotGrantedReason.RefusedInSystemUi -> "refusedInSystemUi"
    is NotGrantedReason.Declined -> DECLINED_PREFIX + encode(reason.at)
    NotGrantedReason.PermanentlyDenied -> "permanentlyDenied"
    is NotGrantedReason.StillMissingAfterSettings -> STILL_MISSING_PREFIX + encode(reason.trip)
    NotGrantedReason.PartialOnly -> "partialOnly"
    NotGrantedReason.Restricted -> "restricted"
    NotGrantedReason.HardwareAbsent -> "hardwareAbsent"
    is NotGrantedReason.ServiceDisabled -> SERVICE_DISABLED_PREFIX + encode(reason.service)
    NotGrantedReason.Unavailable -> "unavailable"
    NotGrantedReason.SettingsUnavailable -> "settingsUnavailable"
    is NotGrantedReason.NotificationChannelDisabled -> if (reason.groupBlocked) GROUP_DISABLED else CHANNEL_DISABLED
}

private fun decodeReason(token: String): NotGrantedReason? = when {
    token == "refusedInSystemUi" -> NotGrantedReason.RefusedInSystemUi
    token == "permanentlyDenied" -> NotGrantedReason.PermanentlyDenied
    token == "partialOnly" -> NotGrantedReason.PartialOnly
    token == "restricted" -> NotGrantedReason.Restricted
    token == "hardwareAbsent" -> NotGrantedReason.HardwareAbsent
    token == "unavailable" -> NotGrantedReason.Unavailable
    token == "settingsUnavailable" -> NotGrantedReason.SettingsUnavailable
    token == CHANNEL_DISABLED -> NotGrantedReason.NotificationChannelDisabled(groupBlocked = false)
    token == GROUP_DISABLED -> NotGrantedReason.NotificationChannelDisabled(groupBlocked = true)
    token.startsWith(DECLINED_PREFIX) ->
        decodeMoment(token.removePrefix(DECLINED_PREFIX))?.let(NotGrantedReason::Declined)
    token.startsWith(STILL_MISSING_PREFIX) ->
        decodeMoment(token.removePrefix(STILL_MISSING_PREFIX))?.let(NotGrantedReason::StillMissingAfterSettings)
    token.startsWith(SERVICE_DISABLED_PREFIX) ->
        decodeService(token.removePrefix(SERVICE_DISABLED_PREFIX))?.let(NotGrantedReason::ServiceDisabled)
    else -> null
}
