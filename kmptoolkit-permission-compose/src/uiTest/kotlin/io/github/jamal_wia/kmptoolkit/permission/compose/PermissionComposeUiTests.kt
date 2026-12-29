package io.github.jamal_wia.kmptoolkit.permission.compose

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.Lifecycle
import io.github.jamal_wia.kmptoolkit.permission.AfterRefusalExplanation
import io.github.jamal_wia.kmptoolkit.permission.AvailabilityHandling
import io.github.jamal_wia.kmptoolkit.permission.DeviceService
import io.github.jamal_wia.kmptoolkit.permission.PermissionAvailability
import io.github.jamal_wia.kmptoolkit.permission.CommonPermission
import io.github.jamal_wia.kmptoolkit.permission.ExplanationMoment
import io.github.jamal_wia.kmptoolkit.permission.ExplanationNext
import io.github.jamal_wia.kmptoolkit.permission.ExplanationPolicy
import io.github.jamal_wia.kmptoolkit.permission.NotGrantedReason
import io.github.jamal_wia.kmptoolkit.permission.Permission
import io.github.jamal_wia.kmptoolkit.permission.PermissionController
import io.github.jamal_wia.kmptoolkit.permission.PermissionFlowState
import io.github.jamal_wia.kmptoolkit.permission.PermissionRequestFlow
import io.github.jamal_wia.kmptoolkit.permission.PermissionStatus
import io.github.jamal_wia.kmptoolkit.permission.RequestSurface
import io.github.jamal_wia.kmptoolkit.permission.testing.FakePermissionController
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private val CAMERA: Permission = CommonPermission.Camera
private val MICROPHONE: Permission = CommonPermission.Microphone

/** What the composition under test is built from; every field is observed by it. */
@OptIn(ExperimentalTestApi::class)
internal class Screen(
    private val test: ComposeUiTest,
    val fake: FakePermissionController,
    refreshOnResume: Boolean = true,
    wrap: (PermissionController) -> PermissionController = { it },
) {
    val host = TestHost()
    var permission: Permission by mutableStateOf(CAMERA)
    var policy: ExplanationPolicy by mutableStateOf(ExplanationPolicy())
    var controller: PermissionController by mutableStateOf(wrap(fake))
    var requiresFullAccess: Boolean by mutableStateOf(false)
    lateinit var flow: PermissionRequestFlow
    var recompositionRequest: Int by mutableStateOf(0)
    var compositions: Int = 0
    lateinit var scope: CoroutineScope
    var request: PermissionExplanationRequest? = null

    val state: PermissionFlowState get() = test.runOnIdle { flow.state.value }

    init {
        test.runOnUiThread { host.handle(Lifecycle.Event.ON_RESUME) }
        test.setContent {
            host.Content {
                recompositionRequest
                compositions++
                val remembered: PermissionRequestFlow = rememberPermissionRequestFlow(
                    permission = permission,
                    controller = controller,
                    // Equal to the previous one, never the same instance.
                    policy = policy.copy(),
                    requiresFullAccess = requiresFullAccess,
                    refreshOnResume = refreshOnResume,
                )
                flow = remembered
                scope = rememberCoroutineScope()
                PermissionExplanationHost(remembered) { asked ->
                    DisposableEffect(asked) {
                        request = asked
                        onDispose { request = null }
                    }
                }
            }
        }
        test.waitForIdle()
    }

    fun act(block: () -> Unit) {
        test.runOnIdle(block)
        test.waitForIdle()
    }

    fun start() {
        act { scope.launch { flow.start() } }
    }

    fun leaveAndReturn() {
        act { host.handle(Lifecycle.Event.ON_PAUSE) }
        act { host.handle(Lifecycle.Event.ON_RESUME) }
    }
}

private val AFTER_REFUSAL: PermissionFlowState =
    PermissionFlowState.AwaitingExplanation(ExplanationMoment.AfterRefusal, ExplanationNext.SystemDialog)
private val SETTINGS_ONLY: PermissionFlowState =
    PermissionFlowState.AwaitingExplanation(ExplanationMoment.SettingsOnly, ExplanationNext.AppSettings)
private val AWAY: PermissionFlowState =
    PermissionFlowState.AwaitingReturnFromSettings(ExplanationMoment.SettingsOnly)

private fun fake(status: PermissionStatus): FakePermissionController = FakePermissionController(status)

@OptIn(ExperimentalTestApi::class)
abstract class PermissionComposeUiTests {

    @Test
    fun `the host calls its content only while an explanation is awaited`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.Denied(explainFirst = true)))
        assertNull(screen.request)

        screen.start()
        val request: PermissionExplanationRequest = screen.request!!
        assertEquals(CAMERA, request.permission)
        assertEquals(ExplanationMoment.AfterRefusal, request.moment)
        assertEquals(ExplanationNext.SystemDialog, request.next)

        screen.act { request.accept() }
        assertEquals(PermissionFlowState.Granted, screen.state)
        assertNull(screen.request)
    }

    @Test
    fun `a request made by accept outlives the explanation it came from`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.Denied(explainFirst = true)))
        screen.start()
        screen.act { screen.fake.holdRequests = true }

        screen.act { screen.request!!.accept() }
        assertEquals(PermissionFlowState.Requesting(RequestSurface.SystemDialog), screen.state)
        assertNull(screen.request)
        screen.act { screen.fake.holdRequests = false }

        assertEquals(PermissionFlowState.Granted, screen.state)
    }

    @Test
    fun `a double accept reaches the flow once`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.PermanentlyDenied))
        screen.start()
        val request: PermissionExplanationRequest = screen.request!!

        screen.act {
            request.accept()
            request.accept()
            request.decline()
        }

        assertEquals(listOf(CAMERA), screen.fake.openedSettings)
        assertEquals(AWAY, screen.state)
    }

    @Test
    fun `a double decline ends the flow once and a later accept does nothing`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.Denied(explainFirst = true)))
        screen.start()
        val request: PermissionExplanationRequest = screen.request!!

        screen.act {
            request.decline()
            request.decline()
            request.accept()
        }

        assertEquals(
            PermissionFlowState.NotGranted(NotGrantedReason.Declined(ExplanationMoment.AfterRefusal)),
            screen.state,
        )
        assertEquals(emptyList(), screen.fake.requests)
    }

    @Test
    fun `an answer to a question the flow has left does not answer the next one`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.Denied(explainFirst = true)), refreshOnResume = false)
        screen.start()
        val stale: PermissionExplanationRequest = screen.request!!

        screen.act { screen.fake.setStatus(CAMERA, PermissionStatus.PermanentlyDenied) }
        screen.start()
        assertEquals(SETTINGS_ONLY, screen.state)

        screen.act {
            stale.accept()
            stale.decline()
        }

        assertEquals(SETTINGS_ONLY, screen.state)
        assertEquals(emptyList(), screen.fake.openedSettings)
    }

    @Test
    fun `every kind of state survives recreation`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.Denied(explainFirst = true)), refreshOnResume = false)

        fun survives(expected: PermissionFlowState) {
            assertEquals(expected, screen.state)
            val before: PermissionRequestFlow = screen.flow
            recreate(screen.host)
            assertNotSame(before, screen.flow)
            assertEquals(expected, screen.state)
        }

        survives(PermissionFlowState.Idle)
        screen.start()
        survives(AFTER_REFUSAL)
        screen.act { screen.request!!.decline() }
        survives(PermissionFlowState.NotGranted(NotGrantedReason.Declined(ExplanationMoment.AfterRefusal)))
        screen.act { screen.fake.setStatus(CAMERA, PermissionStatus.Granted) }
        screen.start()
        survives(PermissionFlowState.Granted)
        screen.act { screen.fake.setStatus(CAMERA, PermissionStatus.Limited) }
        screen.start()
        survives(PermissionFlowState.Limited)
    }

    @Test
    fun `an explanation is shown again after recreation and can be answered`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.Denied(explainFirst = true)))
        screen.start()

        recreate(screen.host)
        screen.act { screen.request!!.accept() }

        assertEquals(PermissionFlowState.Granted, screen.state)
        assertEquals(listOf(CAMERA), screen.fake.requests)
    }

    @Test
    fun `a settings trip restored after process death resolves as still missing`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.PermanentlyDenied))
        screen.start()
        screen.act { screen.request!!.accept() }
        screen.act { screen.host.handle(Lifecycle.Event.ON_PAUSE) }

        screen.act { screen.host.handle(Lifecycle.Event.ON_STOP) }
        recreate(screen.host)
        assertEquals(AWAY, screen.state)
        screen.act { screen.host.handle(Lifecycle.Event.ON_RESUME) }

        assertEquals(
            PermissionFlowState.NotGranted(
                NotGrantedReason.StillMissingAfterSettings(ExplanationMoment.SettingsOnly),
            ),
            screen.state,
        )
    }

    @Test
    fun `a settings trip restored after a grant resolves as granted even without refreshOnResume`() =
        runComposeUiTest {
            val screen = Screen(this, fake(PermissionStatus.PermanentlyDenied), refreshOnResume = false)
            screen.start()
            screen.act { screen.request!!.accept() }
            screen.act { screen.fake.setStatus(CAMERA, PermissionStatus.Granted) }

            recreate(screen.host)

            assertEquals(PermissionFlowState.Granted, screen.state)
        }

    @Test
    fun `returning to the screen refreshes`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.PermanentlyDenied))
        screen.start()
        screen.act { screen.request!!.accept() }
        screen.act { screen.fake.setStatus(CAMERA, PermissionStatus.Granted) }
        assertEquals(AWAY, screen.state)

        screen.leaveAndReturn()

        assertEquals(PermissionFlowState.Granted, screen.state)
    }

    @Test
    fun `without refreshOnResume returning to the screen reads nothing`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.Granted), refreshOnResume = false)

        screen.leaveAndReturn()

        assertEquals(PermissionFlowState.Idle, screen.state)
        assertEquals(emptyList(), screen.fake.checks)
    }

    @Test
    fun `a change of policy or controller or full access keeps the state`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.Denied(explainFirst = true)))
        screen.start()

        var previous: PermissionRequestFlow = screen.flow
        screen.act { screen.policy = ExplanationPolicy(restricted = true) }
        assertNotSame(previous, screen.flow)
        assertEquals(screen.policy, screen.flow.policy)
        assertEquals(AFTER_REFUSAL, screen.state)

        previous = screen.flow
        screen.act { screen.controller = fake(PermissionStatus.Denied(explainFirst = true)) }
        assertNotSame(previous, screen.flow)
        assertEquals(AFTER_REFUSAL, screen.state)

        previous = screen.flow
        screen.act { screen.requiresFullAccess = true }
        assertNotSame(previous, screen.flow)
        assertEquals(true, screen.flow.requiresFullAccess)
        assertEquals(AFTER_REFUSAL, screen.state)
    }

    @Test
    fun `a rebuilt flow is checked against its new policy`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.Denied(explainFirst = true)))
        screen.start()

        screen.act { screen.policy = ExplanationPolicy(afterRefusal = AfterRefusalExplanation.Never) }

        assertEquals(PermissionFlowState.Idle, screen.state)
        assertEquals(emptyList(), screen.fake.requests)
    }

    @Test
    fun `an unchanged recomposition keeps the same flow and reads nothing`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.Denied(explainFirst = true)))
        val first: PermissionRequestFlow = screen.flow
        val compositions: Int = screen.compositions
        val checks: Int = screen.fake.checks.size

        screen.act { screen.recompositionRequest++ }

        assertEquals(compositions + 1, screen.compositions)
        assertSame(first, screen.flow)
        assertEquals(checks, screen.fake.checks.size)
    }

    @Test
    fun `a first composition with refreshOnResume reads a grant already held`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.Granted))

        assertEquals(PermissionFlowState.Granted, screen.state)
        assertEquals(listOf(CAMERA), screen.fake.checks)
    }

    /** A screen on a settings trip for a permission that "Ask every time" leaves permanently denied. */
    private fun ComposeUiTest.awayFromAskEveryTime(refreshOnResume: Boolean): Screen {
        val screen = Screen(this, fake(PermissionStatus.PermanentlyDenied), refreshOnResume = refreshOnResume)
        screen.act {
            screen.fake.setMayPromptWhenPermanentlyDenied(CAMERA, true)
            screen.fake.scriptRequest(CAMERA, PermissionStatus.Granted)
            screen.fake.holdRequests = true
        }
        screen.start()
        screen.act { screen.scope.launch { screen.flow.explanationAccepted() } }
        assertEquals(AWAY, screen.state)
        return screen
    }

    /** The dialog pauses the screen, is answered, and the screen resumes. */
    private fun ComposeUiTest.answerTheDialogOf(screen: Screen) {
        assertEquals(PermissionFlowState.Requesting(RequestSurface.SystemDialog), screen.state)
        screen.act { screen.host.handle(Lifecycle.Event.ON_PAUSE) }
        assertEquals(PermissionFlowState.Requesting(RequestSurface.SystemDialog), screen.state)

        screen.act { screen.fake.holdRequests = false }
        screen.act { screen.host.handle(Lifecycle.Event.ON_RESUME) }

        assertEquals(PermissionFlowState.Granted, screen.state)
        assertEquals(listOf(CAMERA), screen.fake.requests)
    }

    @Test
    fun `the pause of its own dialog does not cancel the request made on the return from settings`() =
        runComposeUiTest {
            val screen: Screen = awayFromAskEveryTime(refreshOnResume = true)
            screen.leaveAndReturn()

            answerTheDialogOf(screen)
        }

    @Test
    fun `a restored trip without refreshOnResume keeps its request through the pause of its dialog`() =
        runComposeUiTest {
            val screen: Screen = awayFromAskEveryTime(refreshOnResume = false)
            screen.act { screen.host.handle(Lifecycle.Event.ON_PAUSE) }
            recreate(screen.host)
            assertEquals(AWAY, screen.state)
            screen.act { screen.host.handle(Lifecycle.Event.ON_RESUME) }

            answerTheDialogOf(screen)
        }

    @Test
    fun `a change of policy while a dialog is up keeps the flow until the answer`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.NotDetermined))
        screen.act {
            screen.fake.holdRequests = true
            screen.fake.scriptRequest(CAMERA, PermissionStatus.Denied(explainFirst = true))
        }
        screen.start()
        val asking: PermissionRequestFlow = screen.flow

        screen.act { screen.policy = ExplanationPolicy(restricted = true) }
        assertSame(asking, screen.flow)
        assertEquals(PermissionFlowState.Requesting(RequestSurface.SystemDialog), screen.state)

        screen.act { screen.fake.holdRequests = false }

        assertNotSame(asking, screen.flow)
        assertEquals(screen.policy, screen.flow.policy)
        assertEquals(PermissionFlowState.NotGranted(NotGrantedReason.RefusedInSystemUi), screen.state)
    }

    @Test
    fun `a new controller while a dialog is up does not lose the refusal`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.NotDetermined))
        screen.act {
            screen.fake.holdRequests = true
            screen.fake.scriptRequest(CAMERA, PermissionStatus.PermanentlyDenied)
        }
        screen.start()
        val asking: PermissionRequestFlow = screen.flow
        val replacement: FakePermissionController = fake(PermissionStatus.PermanentlyDenied)

        screen.act { screen.controller = replacement }
        assertSame(asking, screen.flow)

        screen.act { screen.fake.holdRequests = false }

        assertNotSame(asking, screen.flow)
        assertEquals(SETTINGS_ONLY, screen.state)
    }

    @Test
    fun `a change of policy while a system screen is up keeps the flow until the answer`() =
        runComposeUiTest {
            val screen = Screen(this, fake(PermissionStatus.NotDetermined), wrap = ::SystemScreenController)
            screen.act { screen.policy = ExplanationPolicy(beforeSettingsScreen = false) }
            screen.act {
                screen.fake.holdRequests = true
                screen.fake.scriptRequest(CAMERA, PermissionStatus.Denied(explainFirst = true))
            }
            screen.start()
            val asking: PermissionRequestFlow = screen.flow

            screen.act { screen.policy = ExplanationPolicy(beforeSettingsScreen = false, restricted = true) }
            assertSame(asking, screen.flow)

            screen.act { screen.fake.holdRequests = false }

            assertNotSame(asking, screen.flow)
            assertEquals(
                PermissionFlowState.NotGranted(
                    NotGrantedReason.StillMissingAfterSettings(ExplanationMoment.BeforeSettingsScreen),
                ),
                screen.state,
            )
        }

    @Test
    fun `another permission starts at Idle`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.Denied(explainFirst = true)))
        screen.start()

        screen.act { screen.permission = MICROPHONE }

        assertEquals(MICROPHONE, screen.flow.permission)
        assertEquals(PermissionFlowState.Idle, screen.state)
        assertNull(screen.request)
    }

    @Test
    fun `a state saved for one permission is not restored into another`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.Denied(explainFirst = true)))
        screen.start()
        val saved: Map<String, List<Any?>> = runOnIdle { screen.host.saveable.performSave() }

        screen.act { screen.host.shown = false }
        screen.act {
            screen.host.restoreFrom(saved)
            screen.permission = MICROPHONE
            screen.host.shown = true
        }

        assertEquals(PermissionFlowState.Idle, screen.state)
    }

    @Test
    fun `a channel explanation is restored with its group flag`() = runComposeUiTest {
        val channel: Permission = CommonPermission.NotificationChannel("orders")
        val fake: FakePermissionController = fake(PermissionStatus.Granted)
        fake.setStatus(channel, PermissionStatus.Granted)
        fake.setAvailability(channel, PermissionAvailability.NotificationChannelDisabled(groupBlocked = true))
        val screen = Screen(this, fake, refreshOnResume = false)
        screen.act {
            screen.policy = ExplanationPolicy(notificationChannelDisabled = AvailabilityHandling.Explain)
            screen.permission = channel
        }
        screen.start()
        val asked = PermissionFlowState.AwaitingExplanation(
            ExplanationMoment.NotificationChannelDisabled(groupBlocked = true),
            ExplanationNext.AppSettings,
        )
        assertEquals(asked, screen.state)

        recreate(screen.host)

        assertEquals(asked, screen.state)
    }

    @Test
    fun `an NFC settings trip is restored and resolves as still missing`() = runComposeUiTest {
        val nfc: Permission = CommonPermission.Nfc
        val fake: FakePermissionController = fake(PermissionStatus.Granted)
        fake.setStatus(nfc, PermissionStatus.Granted)
        fake.setAvailability(nfc, PermissionAvailability.ServiceDisabled(DeviceService.Nfc, canOpenSettings = true))
        val screen = Screen(this, fake)
        screen.act {
            screen.policy = ExplanationPolicy(serviceDisabled = AvailabilityHandling.Explain)
            screen.permission = nfc
        }
        screen.start()
        screen.act { screen.request!!.accept() }
        screen.act { screen.host.handle(Lifecycle.Event.ON_PAUSE) }
        screen.act { screen.host.handle(Lifecycle.Event.ON_STOP) }

        recreate(screen.host)
        screen.act { screen.host.handle(Lifecycle.Event.ON_RESUME) }

        assertEquals(
            PermissionFlowState.NotGranted(
                NotGrantedReason.StillMissingAfterSettings(ExplanationMoment.ServiceDisabled(DeviceService.Nfc)),
            ),
            screen.state,
        )
    }

    @Test
    fun `two channels keep separate saved flows`() = runComposeUiTest {
        val orders: Permission = CommonPermission.NotificationChannel("orders")
        val fake: FakePermissionController = fake(PermissionStatus.Denied(explainFirst = true))
        fake.setStatus(orders, PermissionStatus.Denied(explainFirst = true))
        val screen = Screen(this, fake)
        screen.act { screen.permission = orders }
        screen.start()
        assertEquals(AFTER_REFUSAL, screen.state)
        val saved: Map<String, List<Any?>> = runOnIdle { screen.host.saveable.performSave() }

        fun restoreInto(permission: Permission) {
            screen.act { screen.host.shown = false }
            screen.act {
                screen.host.restoreFrom(saved)
                screen.permission = permission
                screen.host.shown = true
            }
        }

        restoreInto(CommonPermission.NotificationChannel("chat"))
        assertEquals(PermissionFlowState.Idle, screen.state)

        restoreInto(orders)
        assertEquals(AFTER_REFUSAL, screen.state)
    }

    @Test
    fun `leaving the composition cancels a request on a dialog`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.NotDetermined))
        screen.act { screen.fake.holdRequests = true }
        screen.start()
        val flow: PermissionRequestFlow = screen.flow
        assertEquals(PermissionFlowState.Requesting(RequestSurface.SystemDialog), screen.state)

        screen.act { screen.host.shown = false }

        assertEquals(PermissionFlowState.Idle, flow.state.value)
    }

    @Test
    fun `a request on a dialog is restored as Idle`() = runComposeUiTest {
        val screen = Screen(this, fake(PermissionStatus.NotDetermined))
        screen.act { screen.fake.holdRequests = true }
        screen.start()

        recreate(screen.host)

        assertEquals(PermissionFlowState.Idle, screen.state)
    }

    @Test
    fun `without refreshOnResume an answer given after a recreation is read on the next resume`() =
        runComposeUiTest {
            val screen = Screen(this, fake(PermissionStatus.NotDetermined), refreshOnResume = false)
            screen.act { screen.fake.holdRequests = true }
            screen.start()

            recreate(screen.host)
            assertEquals(PermissionFlowState.Idle, screen.state)
            screen.act { screen.fake.setStatus(CAMERA, PermissionStatus.Granted) }
            screen.leaveAndReturn()

            assertEquals(PermissionFlowState.Granted, screen.state)

            // Once it has something, the restored flow is not refreshed on resume any more.
            screen.act { screen.fake.setStatus(CAMERA, PermissionStatus.PermanentlyDenied) }
            screen.leaveAndReturn()
            assertEquals(PermissionFlowState.Granted, screen.state)
        }

    @Test
    fun `a request on a system screen is restored as a pending trip`() = runComposeUiTest {
        val screen = Screen(
            this,
            fake(PermissionStatus.NotDetermined),
            refreshOnResume = true,
            wrap = ::SystemScreenController,
        )
        screen.act { screen.policy = ExplanationPolicy(beforeSettingsScreen = false) }
        screen.act { screen.fake.holdRequests = true }
        screen.start()
        screen.act { screen.host.handle(Lifecycle.Event.ON_PAUSE) }
        screen.act { screen.host.handle(Lifecycle.Event.ON_STOP) }

        recreate(screen.host)

        assertEquals(
            PermissionFlowState.AwaitingReturnFromSettings(ExplanationMoment.BeforeSettingsScreen),
            screen.state,
        )
    }
}
