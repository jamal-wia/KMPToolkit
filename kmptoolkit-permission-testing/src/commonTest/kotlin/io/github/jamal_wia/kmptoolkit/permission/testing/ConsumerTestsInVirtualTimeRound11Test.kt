package io.github.jamal_wia.kmptoolkit.permission.testing

import io.github.jamal_wia.kmptoolkit.permission.AvailabilityHandling
import io.github.jamal_wia.kmptoolkit.permission.CommonPermission
import io.github.jamal_wia.kmptoolkit.permission.DeviceService
import io.github.jamal_wia.kmptoolkit.permission.ExplanationMoment
import io.github.jamal_wia.kmptoolkit.permission.ExplanationNext
import io.github.jamal_wia.kmptoolkit.permission.ExplanationPolicy
import io.github.jamal_wia.kmptoolkit.permission.NotGrantedReason
import io.github.jamal_wia.kmptoolkit.permission.Permission
import io.github.jamal_wia.kmptoolkit.permission.PermissionAvailability
import io.github.jamal_wia.kmptoolkit.permission.PermissionController
import io.github.jamal_wia.kmptoolkit.permission.PermissionFlowState
import io.github.jamal_wia.kmptoolkit.permission.PermissionRequestFlow
import io.github.jamal_wia.kmptoolkit.permission.PermissionStatus
import io.github.jamal_wia.kmptoolkit.permission.RequestSurface
import io.github.jamal_wia.kmptoolkit.permission.isGranted
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 06-testing, "The scenarios worth covering": the eight sample tests of the document typed in as printed, over the
 * presenters a consumer writes around `PermissionRequestFlow` (the document leaves the presenters to the reader),
 * and then the consumer tests the document implies but does not print - virtual time, a request held past a
 * timeout, a retry loop with `delay`, an observer on `backgroundScope` - all on the one `runTest` of a real consumer.
 */
class ConsumerTestsInVirtualTimeRound11Test {

    private class RecorderPresenter(controller: PermissionController, scope: CoroutineScope) {
        private val microphone = PermissionRequestFlow(CommonPermission.Microphone, controller)
        private val controller: PermissionController = controller

        var isRecording: Boolean = false
        var isSettingsPromptVisible: Boolean = false
        val permissionState: StateFlow<PermissionFlowState> = microphone.state

        /** Observes the microphone, as the sample's comment says. */
        val isRecordButtonEnabled: StateFlow<Boolean> =
            controller.observe(CommonPermission.Microphone).map { it.isGranted }.stateIn(scope, SharingStarted.Eagerly, false)

        suspend fun onRecordTapped() {
            when (val state: PermissionFlowState = microphone.start()) {
                PermissionFlowState.Granted -> isRecording = true
                is PermissionFlowState.AwaitingExplanation ->
                    isSettingsPromptVisible = state.moment == ExplanationMoment.SettingsOnly
                else -> Unit
            }
        }

        suspend fun onOpenSettingsTapped() {
            microphone.explanationAccepted()
        }
    }

    private class NavigationPresenter(private val controller: PermissionController) {
        suspend fun onStartTapped(): Boolean = controller.check(CommonPermission.Location).let { it.isGranted || it == PermissionStatus.Limited }
    }

    private class CallPresenter(private val controller: PermissionController) {
        suspend fun onCallTapped(): Boolean {
            val answers: Map<Permission, PermissionStatus> = controller.request(listOf(CommonPermission.Camera, CommonPermission.Microphone))
            return answers.values.all { it.isGranted }
        }
    }

    // ---- the document's eight samples ----------------------------------------------------------------------

    @Test
    fun `tapping record starts recording when the microphone is granted`() = runTest {
        val controller = FakePermissionController(defaultStatus = PermissionStatus.Granted)
        val presenter = RecorderPresenter(controller, backgroundScope)

        presenter.onRecordTapped()

        assertTrue(presenter.isRecording)
    }

    @Test
    fun `a first refusal asks the screen for a rationale`() = runTest {
        val controller = FakePermissionController()
        controller.setStatus(CommonPermission.Microphone, PermissionStatus.Denied(explainFirst = true))
        val presenter = RecorderPresenter(controller, backgroundScope)

        presenter.onRecordTapped()

        assertEquals(
            PermissionFlowState.AwaitingExplanation(ExplanationMoment.AfterRefusal, ExplanationNext.SystemDialog),
            presenter.permissionState.value,
        )
        assertTrue(controller.requests.isEmpty(), "no dialog before the user has seen the rationale")
    }

    @Test
    fun `a permanently denied microphone offers system settings instead of another prompt`() = runTest {
        val controller = FakePermissionController()
        controller.setStatus(CommonPermission.Microphone, PermissionStatus.PermanentlyDenied)
        val presenter = RecorderPresenter(controller, backgroundScope)

        presenter.onRecordTapped()
        presenter.onOpenSettingsTapped()

        assertEquals(listOf<Permission>(CommonPermission.Microphone), controller.openedSettings)
        assertTrue(controller.requests.isEmpty())
    }

    @Test
    fun `approximate location still starts navigation`() = runTest {
        val controller = FakePermissionController()
        controller.setStatus(CommonPermission.Location, PermissionStatus.Limited)

        assertTrue(NavigationPresenter(controller).onStartTapped())
    }

    @Test
    fun `an unavailable permission hides the feature instead of offering settings`() = runTest {
        val controller = FakePermissionController(defaultStatus = PermissionStatus.Unavailable)
        val presenter = RecorderPresenter(controller, backgroundScope)

        presenter.onRecordTapped()

        assertFalse(presenter.isSettingsPromptVisible)
        assertTrue(controller.openedSettings.isEmpty())
    }

    @Test
    fun `a permission revoked while the app was away disables the feature`() = runTest(UnconfinedTestDispatcher()) {
        val controller = FakePermissionController(defaultStatus = PermissionStatus.Granted)
        val presenter = RecorderPresenter(controller, backgroundScope) // observes the microphone
        assertTrue(presenter.isRecordButtonEnabled.value, "the granted microphone enables the button before the revocation")

        controller.setStatus(CommonPermission.Microphone, PermissionStatus.NotDetermined)

        assertFalse(presenter.isRecordButtonEnabled.value)
    }

    @Test
    fun `the settings trip sets Granted after openSettings and the screen enables itself`() = runTest(UnconfinedTestDispatcher()) {
        val controller = FakePermissionController()
        controller.setStatus(CommonPermission.Microphone, PermissionStatus.PermanentlyDenied)
        val presenter = RecorderPresenter(controller, backgroundScope)
        presenter.onRecordTapped()
        presenter.onOpenSettingsTapped()
        assertFalse(presenter.isRecordButtonEnabled.value)

        controller.setStatus(CommonPermission.Microphone, PermissionStatus.Granted)

        assertTrue(presenter.isRecordButtonEnabled.value)
    }

    @Test
    fun `the video call asks for camera and microphone together`() = runTest {
        val controller = FakePermissionController()
        controller.scriptRequest(CommonPermission.Camera, PermissionStatus.Granted)
        controller.scriptRequest(CommonPermission.Microphone, PermissionStatus.PermanentlyDenied)

        val started: Boolean = CallPresenter(controller).onCallTapped()

        assertFalse(started)
        assertEquals(listOf(listOf<Permission>(CommonPermission.Camera, CommonPermission.Microphone)), controller.batchRequests)
    }

    @Test
    fun `the checks a presenter made are recorded in order and clearRecordings forgets them`() = runTest {
        val controller = FakePermissionController(defaultStatus = PermissionStatus.Granted)
        RecorderPresenter(controller, backgroundScope).onRecordTapped()
        assertEquals(listOf<Permission>(CommonPermission.Microphone), controller.checks)

        controller.check(CommonPermission.Camera)
        assertEquals(listOf<Permission>(CommonPermission.Microphone, CommonPermission.Camera), controller.checks)

        controller.clearRecordings()
        assertTrue(controller.checks.isEmpty())
        assertEquals(PermissionStatus.Granted, controller.check(CommonPermission.Camera), "clearRecordings keeps the scripted statuses")
    }

    // ---- every explanation moment, as a consumer's screen test drives it --------------------------------------

    private fun asks(moment: ExplanationMoment, next: ExplanationNext): PermissionFlowState =
        PermissionFlowState.AwaitingExplanation(moment, next)

    @Test
    fun `before the first request the screen explains and then the dialog is answered`() = runTest {
        val controller = FakePermissionController()
        val flow = PermissionRequestFlow(CommonPermission.Camera, controller, ExplanationPolicy(beforeFirstRequest = true))

        assertEquals(asks(ExplanationMoment.BeforeFirstRequest, ExplanationNext.SystemDialog), flow.start())
        assertTrue(controller.requests.isEmpty())
        assertEquals(PermissionFlowState.Granted, flow.explanationAccepted())
    }

    @Test
    fun `a settings trip that changed nothing is explained again when the policy asks for it`() = runTest {
        val controller = FakePermissionController(defaultStatus = PermissionStatus.PermanentlyDenied)
        val flow = PermissionRequestFlow(
            CommonPermission.Camera,
            controller,
            ExplanationPolicy(stillMissingAfterSettings = true),
        )

        assertEquals(asks(ExplanationMoment.SettingsOnly, ExplanationNext.AppSettings), flow.start())
        flow.explanationAccepted()
        assertEquals(
            asks(ExplanationMoment.StillMissingAfterSettings(ExplanationMoment.SettingsOnly), ExplanationNext.AppSettings),
            flow.refresh(),
        )
        assertEquals(listOf<Permission>(CommonPermission.Camera), controller.openedSettings)
    }

    @Test
    fun `a request that leaves the app for a system screen is explained and can be held there`() =
        runTest(UnconfinedTestDispatcher()) {
            val controller = FakePermissionController()
            controller.setRequestSurface(CommonPermission.Camera, RequestSurface.SystemScreen)
            val flow = PermissionRequestFlow(CommonPermission.Camera, controller)

            assertEquals(asks(ExplanationMoment.BeforeSettingsScreen, ExplanationNext.SystemScreen), flow.start())
            controller.holdRequests = true
            val accepted = async { flow.explanationAccepted() }
            assertEquals(PermissionFlowState.Requesting(RequestSurface.SystemScreen), flow.state.value)

            controller.holdRequests = false
            assertEquals(PermissionFlowState.Granted, accepted.await())
        }

    @Test
    fun `a partial grant is widened by a scripted dialog or else in the settings`() = runTest {
        val controller = FakePermissionController(defaultStatus = PermissionStatus.Limited)
        val policy = ExplanationPolicy(partialGrant = true)

        val photos = PermissionRequestFlow(CommonPermission.Camera, controller, policy)
        assertEquals(asks(ExplanationMoment.PartialGrant, ExplanationNext.AppSettings), photos.start())

        controller.setRequestSurface(CommonPermission.Location, RequestSurface.SystemDialog)
        controller.scriptRequest(CommonPermission.Location, PermissionStatus.Granted)
        val location = PermissionRequestFlow(CommonPermission.Location, controller, policy)
        assertEquals(asks(ExplanationMoment.PartialGrant, ExplanationNext.SystemDialog), location.start())
        assertEquals(PermissionFlowState.Granted, location.explanationAccepted())
    }

    @Test
    fun `a restriction is explained as information when the policy asks for it`() = runTest {
        val controller = FakePermissionController(defaultStatus = PermissionStatus.Restricted)
        val flow = PermissionRequestFlow(CommonPermission.Camera, controller, ExplanationPolicy(restricted = true))

        assertEquals(asks(ExplanationMoment.Restricted, ExplanationNext.Nothing), flow.start())
        assertEquals(PermissionFlowState.NotGranted(NotGrantedReason.Restricted), flow.explanationAccepted())
    }

    @Test
    fun `a switched-off service is explained and resolved after the trip to its settings`() = runTest {
        val controller = FakePermissionController(defaultStatus = PermissionStatus.Granted)
        controller.setAvailability(
            CommonPermission.Location,
            PermissionAvailability.ServiceDisabled(DeviceService.Location, canOpenSettings = true),
        )
        val moment = ExplanationMoment.ServiceDisabled(DeviceService.Location)
        val flow = PermissionRequestFlow(
            CommonPermission.Location,
            controller,
            ExplanationPolicy(serviceDisabled = AvailabilityHandling.Explain),
        )

        assertEquals(asks(moment, ExplanationNext.ServiceSettings), flow.start())
        assertEquals(PermissionFlowState.AwaitingReturnFromSettings(moment), flow.explanationAccepted())
        assertEquals(listOf(DeviceService.Location), controller.openedServiceSettings)

        controller.setAvailability(CommonPermission.Location, PermissionAvailability.Available)
        assertEquals(PermissionFlowState.Granted, flow.refresh())
        assertTrue(controller.requests.isEmpty())
    }

    @Test
    fun `absent hardware ends the flow by default and can be explained`() = runTest {
        val controller = FakePermissionController()
        controller.defaultAvailability = PermissionAvailability.HardwareAbsent

        assertEquals(
            PermissionFlowState.NotGranted(NotGrantedReason.HardwareAbsent),
            PermissionRequestFlow(CommonPermission.Camera, controller).start(),
        )
        assertEquals(
            asks(ExplanationMoment.HardwareAbsent, ExplanationNext.Nothing),
            PermissionRequestFlow(
                CommonPermission.Camera,
                controller,
                ExplanationPolicy(hardwareAbsent = AvailabilityHandling.Explain),
            ).start(),
        )
        assertTrue(controller.requests.isEmpty())
    }

    // ---- virtual time ---------------------------------------------------------------------------------------

    @Test
    fun `a request held past a consumer timeout in virtual time still keeps the answer`() = runTest {
        val controller = FakePermissionController()
        controller.scriptRequest(CommonPermission.Microphone, PermissionStatus.Granted)
        controller.holdRequests = true

        val outcome = async { withTimeoutOrNull(5.seconds) { controller.request(CommonPermission.Microphone) } }
        advanceTimeBy(5.seconds + 1.milliseconds)
        runCurrent()
        assertNull(outcome.await(), "the held request must time out in virtual time")
        controller.holdRequests = false

        assertEquals(PermissionStatus.Granted, controller.check(CommonPermission.Microphone))
    }

    @Test
    fun `a polling consumer sees a grant made in settings after the virtual seconds it waited`() = runTest {
        val controller = FakePermissionController()
        controller.setStatus(CommonPermission.Camera, PermissionStatus.PermanentlyDenied)
        var polls = 0
        val done = MutableStateFlow(false)
        launch {
            while (!controller.check(CommonPermission.Camera).isGranted) {
                polls++
                delay(1.seconds)
            }
            done.value = true
        }

        advanceTimeBy(3.seconds)
        runCurrent()
        assertFalse(done.value)
        controller.setStatus(CommonPermission.Camera, PermissionStatus.Granted)
        advanceTimeBy(1.seconds)
        runCurrent()

        assertTrue(done.value)
        assertEquals(4, polls)
    }

    @Test
    fun `an observer on the background scope under a standard dispatcher gets each different status once`() = runTest {
        val controller = FakePermissionController()
        val seen: MutableList<PermissionStatus> = mutableListOf()
        backgroundScope.launch { controller.observe(CommonPermission.Camera).collect { seen += it } }
        runCurrent()

        controller.setStatus(CommonPermission.Camera, PermissionStatus.Granted)
        runCurrent()
        controller.setStatus(CommonPermission.Camera, PermissionStatus.Granted)
        runCurrent()
        // A flip and flip back before the collector runs is not a change the consumer can see.
        controller.setStatus(CommonPermission.Camera, PermissionStatus.Denied(explainFirst = false))
        controller.setStatus(CommonPermission.Camera, PermissionStatus.Granted)
        runCurrent()
        controller.setStatus(CommonPermission.Camera, PermissionStatus.PermanentlyDenied)
        runCurrent()

        assertEquals(
            listOf(PermissionStatus.NotDetermined, PermissionStatus.Granted, PermissionStatus.PermanentlyDenied),
            seen,
        )
    }

    @Test
    fun `a thousand held requests resolve in the order they were made and the cancelled queued half changes nothing`() = runTest {
        val controller = FakePermissionController()
        val permissions: List<Permission> = listOf(CommonPermission.Camera, CommonPermission.Microphone)
        controller.scriptRequest(CommonPermission.Camera, PermissionStatus.Granted)
        controller.scriptRequest(CommonPermission.Microphone, PermissionStatus.PermanentlyDenied)
        controller.holdRequests = true
        val finished: MutableList<Int> = mutableListOf()
        val jobs = List(1000) { index ->
            launch {
                controller.request(permissions[index % 2])
                finished += index
            }
        }
        runCurrent()
        // Cancel every request after the first from the second half; the first one's dialog is up.
        jobs.drop(500).forEach { it.cancel() }
        runCurrent()

        controller.holdRequests = false
        runCurrent()

        assertEquals((0 until 500).toList(), finished.take(finished.size), "the requests of the live half resolve in the order they were made")
        assertEquals(PermissionStatus.Granted, controller.check(CommonPermission.Camera))
        assertEquals(PermissionStatus.PermanentlyDenied, controller.check(CommonPermission.Microphone))
        assertEquals(1000, controller.requests.size)
    }
}
