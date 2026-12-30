package io.github.jamal_wia.kmptoolkit.permission

import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * `PermissionRequestFlow` against its documented transition table, as an oracle written from the table
 * alone: a seeded random walk of every event over every status, availability, request surface and
 * policy, comparing the returned state, `state.value`, the request count and the screens opened.
 *
 * | 7.x row of this walk | now |
 * |---|---|
 * | `start` to `Granted` / `Limited` | the same, or `NotGranted(PartialOnly)` with full access required |
 * | `start` to `AwaitingRationale` | `AwaitingExplanation(AfterRefusal, SystemDialog)` |
 * | `start` to `AwaitingSettings` | `AwaitingExplanation(SettingsOnly, AppSettings)` |
 * | `start` to `Unavailable` | `NotGranted(Unavailable)` or `NotGranted(Restricted)` |
 * | `rationaleAcknowledged` | `explanationAccepted` |
 * | `rationaleDismissed`, `settingsDeclined` | `explanationDeclined` |
 * | refused request to `Denied` | `NotGranted(RefusedInSystemUi)` |
 * | `openSettings` | `explanationAccepted` at `next == AppSettings`; the screen count is compared on every step |
 * | `refresh` | T14 to T26 of the table |
 * | `reset` | the same |
 * | observe state | the same |
 */
class FlowTableFuzzTest {

    private enum class Kind { Unavailable, Hardware, Restricted, Service, Usable, Partial, SettingsOnly, Screen, First, Refused }

    private data class Obstacle(val kind: Kind, val moment: ExplanationMoment?, val next: ExplanationNext)

    private val statuses: List<PermissionStatus> = listOf(
        PermissionStatus.Granted,
        PermissionStatus.Limited,
        PermissionStatus.Denied(explainFirst = true),
        PermissionStatus.Denied(explainFirst = false),
        PermissionStatus.PermanentlyDenied,
        PermissionStatus.NotDetermined,
        PermissionStatus.Restricted,
        PermissionStatus.Unavailable,
    )

    private val blocked: List<PermissionAvailability> = listOf(
        PermissionAvailability.HardwareAbsent,
        PermissionAvailability.ServiceDisabled(DeviceService.Location, canOpenSettings = true),
        PermissionAvailability.ServiceDisabled(DeviceService.Location, canOpenSettings = false),
        PermissionAvailability.ServiceDisabled(DeviceService.Location, canOpenSettings = true, readsAsRefusal = true),
        PermissionAvailability.ServiceDisabled(DeviceService.Bluetooth, canOpenSettings = true),
        PermissionAvailability.ServiceDisabled(DeviceService.Bluetooth, canOpenSettings = false),
    )

    private fun randomPolicy(random: Random): ExplanationPolicy = ExplanationPolicy(
        beforeFirstRequest = random.nextBoolean(),
        afterRefusal = AfterRefusalExplanation.entries.random(random),
        settingsOnly = random.nextBoolean(),
        stillMissingAfterSettings = random.nextBoolean(),
        beforeSettingsScreen = random.nextBoolean(),
        partialGrant = random.nextBoolean(),
        restricted = random.nextBoolean(),
        serviceDisabled = AvailabilityHandling.entries.random(random),
        hardwareAbsent = AvailabilityHandling.entries.random(random),
    )

    /** The table, over what [controller] answers right now. */
    private class Oracle(
        private val controller: ScriptedPermissionController,
        private val policy: ExplanationPolicy,
        private val full: Boolean,
    ) {
        fun surfaceFor(status: PermissionStatus): RequestSurface =
            controller.surface ?: if (status.canPrompt) RequestSurface.SystemDialog else RequestSurface.None

        fun classify(status: PermissionStatus): Obstacle {
            val availability: PermissionAvailability = controller.availability
            val surface: RequestSurface = surfaceFor(status)
            val nothing: ExplanationNext = ExplanationNext.None
            return when {
                status == PermissionStatus.Unavailable -> Obstacle(Kind.Unavailable, null, nothing)
                availability == PermissionAvailability.HardwareAbsent && policy.hardwareAbsent != AvailabilityHandling.Ignore ->
                    Obstacle(Kind.Hardware, ExplanationMoment.HardwareAbsent, nothing)
                status == PermissionStatus.Restricted -> Obstacle(Kind.Restricted, ExplanationMoment.Restricted, nothing)
                availability is PermissionAvailability.ServiceDisabled &&
                    (
                        (policy.serviceDisabled != AvailabilityHandling.Ignore &&
                            (status == PermissionStatus.Granted || status == PermissionStatus.Limited ||
                                status == PermissionStatus.PermanentlyDenied)) ||
                            (availability.readsAsRefusal && status != PermissionStatus.Granted &&
                                status != PermissionStatus.Limited)
                        ) ->
                    Obstacle(
                        Kind.Service,
                        ExplanationMoment.ServiceDisabled(availability.service),
                        if (availability.canOpenSettings) ExplanationNext.ServiceSettings else nothing,
                    )
                status == PermissionStatus.Granted -> Obstacle(Kind.Usable, null, nothing)
                status == PermissionStatus.Limited -> Obstacle(
                    Kind.Partial,
                    ExplanationMoment.PartialGrant,
                    if (surface == RequestSurface.SystemDialog) ExplanationNext.SystemDialog else ExplanationNext.AppSettings,
                )
                status == PermissionStatus.PermanentlyDenied || surface == RequestSurface.None ->
                    Obstacle(Kind.SettingsOnly, ExplanationMoment.SettingsOnly, ExplanationNext.AppSettings)
                surface == RequestSurface.SystemScreen ->
                    Obstacle(Kind.Screen, ExplanationMoment.BeforeSettingsScreen, ExplanationNext.SystemScreen)
                status is PermissionStatus.Denied ->
                    Obstacle(Kind.Refused, ExplanationMoment.AfterRefusal, ExplanationNext.SystemDialog)
                else -> Obstacle(Kind.First, ExplanationMoment.BeforeFirstRequest, ExplanationNext.SystemDialog)
            }
        }

        fun partialRest(): PermissionFlowState =
            if (full) PermissionFlowState.NotGranted(NotGrantedReason.PartialOnly) else PermissionFlowState.Limited

        /** `null`: the policy asks the system straight away, on the surface `obstacle.next` names. */
        fun decide(obstacle: Obstacle, status: PermissionStatus): PermissionFlowState? {
            fun explain(): PermissionFlowState =
                PermissionFlowState.AwaitingExplanation(checkNotNull(obstacle.moment), obstacle.next)
            fun end(reason: NotGrantedReason): PermissionFlowState = PermissionFlowState.NotGranted(reason)
            return when (obstacle.kind) {
                Kind.Unavailable -> end(NotGrantedReason.Unavailable)
                Kind.Hardware ->
                    if (policy.hardwareAbsent == AvailabilityHandling.Explain) explain() else end(NotGrantedReason.HardwareAbsent)
                Kind.Restricted -> if (policy.restricted) explain() else end(NotGrantedReason.Restricted)
                Kind.Service ->
                    if (policy.serviceDisabled == AvailabilityHandling.Explain ||
                        (policy.serviceDisabled == AvailabilityHandling.Ignore && policy.settingsOnly)
                    ) {
                        explain()
                    } else {
                        end(NotGrantedReason.ServiceDisabled((obstacle.moment as ExplanationMoment.ServiceDisabled).service))
                    }
                Kind.Usable -> PermissionFlowState.Granted
                Kind.Partial -> if (policy.partialGrant) explain() else partialRest()
                Kind.SettingsOnly -> if (policy.settingsOnly) explain() else end(NotGrantedReason.PermanentlyDenied)
                Kind.Screen -> if (policy.beforeSettingsScreen) explain() else null
                Kind.First -> if (policy.beforeFirstRequest) explain() else null
                Kind.Refused -> {
                    val stop: Boolean = when (policy.afterRefusal) {
                        AfterRefusalExplanation.Always -> true
                        AfterRefusalExplanation.WhenAdvised -> (status as PermissionStatus.Denied).explainFirst
                        AfterRefusalExplanation.Never -> false
                    }
                    if (stop) explain() else null
                }
            }
        }

        fun underlying(moment: ExplanationMoment): ExplanationMoment =
            if (moment is ExplanationMoment.StillMissingAfterSettings) moment.trip else moment

        fun ending(asked: PermissionFlowState.AwaitingExplanation): PermissionFlowState {
            val moment: ExplanationMoment = underlying(asked.moment)
            if (moment == ExplanationMoment.PartialGrant) return partialRest()
            val fact: NotGrantedReason? = when {
                asked.next != ExplanationNext.None -> null
                moment == ExplanationMoment.Restricted -> NotGrantedReason.Restricted
                moment == ExplanationMoment.HardwareAbsent -> NotGrantedReason.HardwareAbsent
                moment is ExplanationMoment.ServiceDisabled -> NotGrantedReason.ServiceDisabled(moment.service)
                else -> null
            }
            return PermissionFlowState.NotGranted(fact ?: NotGrantedReason.Declined(asked.moment))
        }

        /** R1 to R3; `null` where the trip is over and a request is what is left. */
        fun afterTrip(trip: ExplanationMoment, rows: MutableSet<String>): PermissionFlowState? {
            val status: PermissionStatus = controller.status
            val obstacle: Obstacle = classify(status)
            if (obstacle.moment != trip) {
                val decided: PermissionFlowState? = decide(obstacle, status)
                rows += when (decided) {
                    null -> "R4"
                    is PermissionFlowState.AwaitingExplanation -> "T16"
                    else -> "T15"
                }
                return decided
            }
            rows += "T14"
            return when {
                policy.stillMissingAfterSettings -> PermissionFlowState.AwaitingExplanation(
                    ExplanationMoment.StillMissingAfterSettings(trip),
                    obstacle.next,
                )
                trip == ExplanationMoment.PartialGrant && !full -> PermissionFlowState.Limited
                else -> PermissionFlowState.NotGranted(NotGrantedReason.StillMissingAfterSettings(trip))
            }
        }

        fun afterAnswer(answer: PermissionStatus, surface: RequestSurface): PermissionFlowState = when (answer) {
            PermissionStatus.Granted, PermissionStatus.Limited -> {
                val obstacle: Obstacle = classify(answer)
                if (obstacle.kind == Kind.Partial) partialRest() else decide(obstacle, answer) ?: PermissionFlowState.Idle
            }
            PermissionStatus.PermanentlyDenied -> decide(classify(answer), answer) ?: PermissionFlowState.Idle
            PermissionStatus.Restricted -> checkNotNull(
                decide(Obstacle(Kind.Restricted, ExplanationMoment.Restricted, ExplanationNext.None), answer),
            )
            PermissionStatus.Unavailable -> PermissionFlowState.NotGranted(NotGrantedReason.Unavailable)
            is PermissionStatus.Denied, PermissionStatus.NotDetermined -> when {
                surface != RequestSurface.SystemScreen ->
                    PermissionFlowState.NotGranted(NotGrantedReason.RefusedInSystemUi)
                policy.stillMissingAfterSettings -> PermissionFlowState.AwaitingExplanation(
                    ExplanationMoment.StillMissingAfterSettings(ExplanationMoment.BeforeSettingsScreen),
                    ExplanationNext.SystemScreen,
                )
                else -> PermissionFlowState.NotGranted(
                    NotGrantedReason.StillMissingAfterSettings(ExplanationMoment.BeforeSettingsScreen),
                )
            }
        }

        fun grantNow(): PermissionFlowState? {
            val obstacle: Obstacle = classify(controller.status)
            val usable: Boolean =
                controller.status == PermissionStatus.Granted || controller.status == PermissionStatus.Limited
            return when {
                !usable -> null
                obstacle.kind == Kind.Usable -> PermissionFlowState.Granted
                obstacle.kind == Kind.Partial -> partialRest()
                else -> null
            }
        }

        fun factGone(reason: NotGrantedReason): Boolean = when (reason) {
            NotGrantedReason.Restricted -> controller.status != PermissionStatus.Restricted
            NotGrantedReason.Unavailable -> controller.status != PermissionStatus.Unavailable
            NotGrantedReason.HardwareAbsent -> controller.availability != PermissionAvailability.HardwareAbsent
            is NotGrantedReason.ServiceDisabled ->
                (controller.availability as? PermissionAvailability.ServiceDisabled)?.service != reason.service
            else -> false
        }
    }

    @Test
    fun `ten thousand random events follow the documented table`() = runTest {
        val rows: MutableSet<String> = mutableSetOf()
        repeat(EPISODES) { episode ->
            val seed: Int = SEED + episode
            val random = Random(seed)
            val policy: ExplanationPolicy = if (episode % 10 == 0) ExplanationPolicy() else randomPolicy(random)
            val full: Boolean = random.nextBoolean()
            val controller = ScriptedPermissionController()
            val flow = PermissionRequestFlow(CommonPermission.Camera, controller, policy, full)
            val oracle = Oracle(controller, policy, full)
            val seen: MutableList<PermissionFlowState> = mutableListOf(PermissionFlowState.Idle)
            var model: PermissionFlowState = PermissionFlowState.Idle
            var requests = 0
            var appScreens = 0
            var serviceScreens = 0

            repeat(STEPS) { step ->
                // Counted only if the step's read succeeds: a step that threw ran no transition.
                val reached: MutableSet<String> = mutableSetOf()
                if (step == 0 || random.nextInt(3) != 0) {
                    controller.status = statuses.random(random)
                    controller.availability =
                        if (random.nextInt(3) == 0) blocked.random(random) else PermissionAvailability.Available
                    controller.surface = if (random.nextInt(3) == 0) RequestSurface.entries.random(random) else null
                }
                controller.requestOutcome = statuses.random(random)
                controller.settingsAvailable = random.nextBoolean()
                controller.serviceSettingsAvailable = random.nextBoolean()
                val failRead: Boolean = random.nextInt(20) == 0
                val failCheck: Boolean = random.nextBoolean()
                val failRequest: Boolean = random.nextInt(10) == 0
                val event: Int = random.nextInt(10)
                val at = "seed $seed step $step event $event from $model (policy $policy, full $full)"
                val before: Int = controller.requestCount
                controller.whileChecking = { if (failRead && failCheck) throw IllegalStateException("read") }
                controller.whileReadingAvailability = {
                    if (failRead && !failCheck && controller.requestCount == before) throw IllegalStateException("read")
                }
                var prompted: RequestSurface? = null
                controller.whileRequesting = {
                    val running: PermissionFlowState = flow.state.value
                    assertEquals(PermissionFlowState.Requesting(checkNotNull(prompted)), running, at)
                    assertEquals(running, flow.start(), at)
                    assertEquals(running, flow.refresh(), at)
                    assertEquals(running, flow.explanationAccepted(), at)
                    assertEquals(running, flow.explanationDeclined(), at)
                    assertEquals(running, flow.reset(), at)
                    assertEquals(running, flow.restore(PermissionFlowState.Granted), at)
                    reached += "T1"
                    if (failRequest) throw CancellationException("request")
                }

                // What the model expects: a state, or a request on `prompted`.
                var expected: PermissionFlowState = model
                var reads = false
                var openFailedOrNot: PermissionFlowState? = null
                fun request(surface: RequestSurface) {
                    prompted = surface
                    requests++
                    expected = if (failRequest) {
                        reached += if (surface == RequestSurface.SystemScreen) "T13" else "T12"
                        if (surface == RequestSurface.SystemScreen) {
                            PermissionFlowState.AwaitingReturnFromSettings(ExplanationMoment.BeforeSettingsScreen)
                        } else {
                            PermissionFlowState.Idle
                        }
                    } else {
                        // The answer is classified with the availability and surface of this step.
                        oracle.afterAnswer(controller.requestOutcome, surface)
                    }
                }
                fun promptSurface(obstacle: Obstacle): RequestSurface =
                    if (obstacle.next == ExplanationNext.SystemScreen) RequestSurface.SystemScreen else RequestSurface.SystemDialog

                var saved: PermissionFlowState = PermissionFlowState.Idle
                when (event) {
                    0, 1 -> {
                        reads = true
                        val from: PermissionFlowState = model
                        val obstacle: Obstacle = oracle.classify(controller.status)
                        val decided: PermissionFlowState? = when {
                            from is PermissionFlowState.AwaitingReturnFromSettings -> {
                                reached += "T4"
                                oracle.afterTrip(from.trip, reached)
                            }
                            from is PermissionFlowState.AwaitingExplanation &&
                                from.moment is ExplanationMoment.StillMissingAfterSettings &&
                                obstacle.moment == oracle.underlying(from.moment) -> from.copy(next = obstacle.next)
                            else -> oracle.decide(obstacle, controller.status)
                        }
                        if (decided == null) {
                            reached += "T3"
                            if (!failRead) request(promptSurface(obstacle))
                        } else {
                            reached += "T2"
                            expected = decided
                        }
                    }
                    2, 3 -> if (model is PermissionFlowState.AwaitingExplanation) {
                        reads = true
                        val asked = model as PermissionFlowState.AwaitingExplanation
                        val obstacle: Obstacle = oracle.classify(controller.status)
                        val fresh: PermissionFlowState? = oracle.decide(obstacle, controller.status)
                        val moment: ExplanationMoment = oracle.underlying(asked.moment)
                        when {
                            fresh == null -> {
                                reached += "T6"
                                if (!failRead) request(promptSurface(obstacle))
                            }
                            fresh !is PermissionFlowState.AwaitingExplanation || obstacle.moment != moment -> {
                                reached += "T5"
                                expected = fresh
                            }
                            fresh.next == ExplanationNext.SystemDialog -> {
                                reached += "T7"
                                if (!failRead) request(RequestSurface.SystemDialog)
                            }
                            fresh.next == ExplanationNext.SystemScreen -> {
                                reached += "T7"
                                if (!failRead) request(RequestSurface.SystemScreen)
                            }
                            fresh.next == ExplanationNext.None -> {
                                reached += "T10"
                                expected = oracle.ending(asked.copy(next = ExplanationNext.None))
                            }
                            else -> {
                                val app: Boolean = fresh.next == ExplanationNext.AppSettings
                                reached += if (app) "T8" else "T9"
                                val opens: Boolean =
                                    if (app) controller.settingsAvailable else controller.serviceSettingsAvailable
                                expected = if (opens) {
                                    PermissionFlowState.AwaitingReturnFromSettings(moment)
                                } else {
                                    PermissionFlowState.NotGranted(NotGrantedReason.SettingsUnavailable)
                                }
                                if (!failRead) if (app) appScreens++ else serviceScreens++
                                openFailedOrNot = expected
                            }
                        }
                    }
                    4 -> {
                        val from: PermissionFlowState = model
                        if (from is PermissionFlowState.AwaitingExplanation) {
                            reached += "T11"
                            expected = oracle.ending(from)
                        }
                    }
                    5, 6 -> {
                        reads = true
                        val from: PermissionFlowState = model
                        expected = when (from) {
                            PermissionFlowState.Idle -> oracle.grantNow()?.also { reached += "T21" }
                                ?: from.also { reached += "T22" }
                            PermissionFlowState.Granted, PermissionFlowState.Limited ->
                                oracle.grantNow()?.also { reached += "T23" }
                                    ?: PermissionFlowState.Idle.also { reached += "T24" }
                            is PermissionFlowState.NotGranted ->
                                oracle.grantNow()?.takeIf { it !is PermissionFlowState.NotGranted }?.also { reached += "T25" }
                                    ?: if (oracle.factGone(from.reason)) {
                                        PermissionFlowState.Idle
                                    } else {
                                        reached += "T26"
                                        from
                                    }
                            is PermissionFlowState.AwaitingExplanation -> {
                                val obstacle: Obstacle = oracle.classify(controller.status)
                                val next: PermissionFlowState =
                                    if (from.moment is ExplanationMoment.StillMissingAfterSettings &&
                                        obstacle.moment == oracle.underlying(from.moment)
                                    ) {
                                        from.copy(next = obstacle.next)
                                    } else {
                                        oracle.decide(obstacle, controller.status) ?: PermissionFlowState.Idle
                                    }
                                reached += when (next) {
                                    from -> "T18"
                                    PermissionFlowState.Idle -> "T20"
                                    else -> "T19"
                                }
                                next
                            }
                            is PermissionFlowState.AwaitingReturnFromSettings ->
                                oracle.afterTrip(from.trip, reached) ?: PermissionFlowState.Idle.also { reached += "T17" }
                            is PermissionFlowState.Requesting -> error("$at: the walk never rests at Requesting")
                        }
                    }
                    7 -> {
                        reached += "T27"
                        expected = PermissionFlowState.Idle
                    }
                    8 -> {
                        saved = seen.random(random)
                        if (model == PermissionFlowState.Idle) {
                            reached += "T28"
                            expected = saved
                        } else {
                            reached += "T29"
                        }
                    }
                }
                val throws: Boolean = reads && failRead
                if (throws) {
                    expected = model
                    prompted = null
                }

                var failure: Throwable? = null
                var returned: PermissionFlowState? = null
                try {
                    returned = when (event) {
                        0, 1 -> flow.start()
                        2, 3 -> flow.explanationAccepted()
                        4 -> flow.explanationDeclined()
                        5, 6 -> flow.refresh()
                        7 -> flow.reset()
                        8 -> flow.restore(saved)
                        else -> flow.state.value
                    }
                } catch (thrown: CancellationException) {
                    failure = thrown
                } catch (thrown: IllegalStateException) {
                    failure = thrown
                }
                model = expected
                assertEquals(
                    if (throws) "read" else if (failRequest && prompted != null) "request" else null,
                    failure?.message,
                    "$at: what reached the caller",
                )
                if (failure == null) assertEquals(model, returned, "$at: returned the wrong state")
                assertEquals(model, flow.state.value, "$at: left state.value out of step")
                assertEquals(requests, controller.requestCount, "$at: the number of system requests")
                assertEquals(appScreens, controller.openedSettings.size, "$at: settings screens opened")
                assertEquals(serviceScreens, controller.openedServiceSettings.size, "$at: service screens opened")
                openFailedOrNot?.let { reached += if (it is PermissionFlowState.NotGranted) "openFailed" else "opened" }
                if (throws) rows += "T30" else rows += reached
                seen += model
            }
        }
        val all: Set<String> =
            (1..30).map { "T$it" }.toSet() + setOf("openFailed", "opened")
        assertEquals(emptySet(), all - rows, "seeds $SEED..${SEED + EPISODES - 1}: rows the walk never reached")
        assertTrue(EPISODES * STEPS >= 10_000)
    }

    private companion object {
        const val SEED: Int = 20261108
        const val EPISODES: Int = 400
        const val STEPS: Int = 100
    }
}
