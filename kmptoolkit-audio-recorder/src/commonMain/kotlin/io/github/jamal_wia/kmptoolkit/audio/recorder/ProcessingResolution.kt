package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode

/**
 * A request whose [Toggle.IF_AVAILABLE] features are decided: each one is [Toggle.ON] or [Toggle.OFF] in
 * [request], which is what an engine is asked for.
 *
 * @param report what the engine answered for [request].
 * @param refused why each best-effort feature that was switched off cannot be given.
 */
internal class ResolvedProcessing(
    val request: RecordingRequest,
    val report: SupportReport,
    val refused: Map<ProcessingFeature, Support.No>,
)

/** Which best-effort feature goes first when the platform refuses only the combination: the least essential one. */
private val GIVE_UP_ORDER: List<ProcessingFeature> = listOf(
    ProcessingFeature.VOICE_ISOLATION,
    ProcessingFeature.GAIN_CONTROL,
    ProcessingFeature.NOISE_SUPPRESSION,
    ProcessingFeature.ECHO_CANCELLATION,
)

internal fun ProcessingRequest.toggle(feature: ProcessingFeature): Toggle = when (feature) {
    ProcessingFeature.NOISE_SUPPRESSION -> noiseSuppression
    ProcessingFeature.ECHO_CANCELLATION -> echoCancellation
    ProcessingFeature.GAIN_CONTROL -> gainControl
    ProcessingFeature.VOICE_ISOLATION -> voiceIsolation
}

/** A copy that asks for [value] in each of [features]. */
internal fun ProcessingRequest.with(features: Collection<ProcessingFeature>, value: Toggle): ProcessingRequest {
    fun pick(feature: ProcessingFeature): Toggle = if (feature in features) value else toggle(feature)
    return ProcessingRequest(
        noiseSuppression = pick(ProcessingFeature.NOISE_SUPPRESSION),
        echoCancellation = pick(ProcessingFeature.ECHO_CANCELLATION),
        gainControl = pick(ProcessingFeature.GAIN_CONTROL),
        voiceIsolation = pick(ProcessingFeature.VOICE_ISOLATION),
    )
}

/**
 * The largest set of the best-effort features of [request] that [support] does not refuse: all of them are asked
 * first, what the platform lacks is switched off, and of a refused combination one feature at a time.
 */
internal suspend fun resolveProcessing(
    request: RecordingRequest,
    support: suspend (RecordingRequest) -> SupportReport,
): ResolvedProcessing {
    val bestEffort: List<ProcessingFeature> =
        ProcessingFeature.entries.filter { request.processing.toggle(it) == Toggle.IF_AVAILABLE }
    var current: RecordingRequest = request.withProcessing(request.processing.with(bestEffort, Toggle.ON))
    val refused: MutableMap<ProcessingFeature, Support.No> = mutableMapOf()
    while (true) {
        val report: SupportReport = support(current)
        val now: Map<ProcessingFeature, Support.No> = bestEffort
            .filter { current.processing.toggle(it) == Toggle.ON }
            .mapNotNull { feature -> (report.processing[feature] as? Support.No)?.let { feature to it } }
            .toMap()
        if (now.isEmpty()) return ResolvedProcessing(current, report, refused)
        val lacking: List<ProcessingFeature> =
            now.filterValues { it.reason.code != UnsupportedCode.COMBINATION_NOT_OFFERED }.keys.toList()
        val dropped: List<ProcessingFeature> = lacking.ifEmpty { listOf(GIVE_UP_ORDER.first { it in now }) }
        dropped.forEach { refused[it] = now.getValue(it) }
        current = current.withProcessing(current.processing.with(dropped, Toggle.OFF))
    }
}

/**
 * [resolved] with the wish about other apps' audio decided. A request without a policy asks for the default one. A
 * best-effort wish the platform refuses is replaced by [OtherAppsAudio.MIX], and where even that policy is refused (an
 * app-owned session), by none. A refusal of the built-in output stays one.
 */
internal suspend fun resolvePlayback(
    resolved: ResolvedProcessing,
    support: suspend (RecordingRequest) -> SupportReport,
): ResolvedProcessing {
    var current: ResolvedProcessing = resolved
    if (current.request.playback == null) {
        val explicit: RecordingRequest = current.request.withPlayback(PlaybackPolicy())
        current = ResolvedProcessing(explicit, support(explicit), current.refused)
    }
    val policy: PlaybackPolicy = current.request.playbackOrDefault
    if (policy.otherAppsRequired || current.report.playback !is Support.No) return current
    val mixing: RecordingRequest = current.request.withPlayback(
        PlaybackPolicy(policy.builtInOutput, OtherAppsAudio.MIX, otherAppsRequired = false),
    )
    val report: SupportReport = support(mixing)
    if (report.playback !is Support.No) return ResolvedProcessing(mixing, report, current.refused)
    if (policy.builtInOutput != BuiltInOutput.LOUDSPEAKER) return current
    val none: RecordingRequest = current.request.withPlayback(null)
    return ResolvedProcessing(none, support(none), current.refused)
}
