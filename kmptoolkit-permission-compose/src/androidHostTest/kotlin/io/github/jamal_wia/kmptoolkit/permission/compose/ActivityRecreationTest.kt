package io.github.jamal_wia.kmptoolkit.permission.compose

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import io.github.jamal_wia.kmptoolkit.permission.CommonPermission
import io.github.jamal_wia.kmptoolkit.permission.ExplanationMoment
import io.github.jamal_wia.kmptoolkit.permission.ExplanationNext
import io.github.jamal_wia.kmptoolkit.permission.PermissionFlowState
import io.github.jamal_wia.kmptoolkit.permission.PermissionRequestFlow
import io.github.jamal_wia.kmptoolkit.permission.PermissionStatus
import android.os.Bundle
import android.os.Looper
import io.github.jamal_wia.kmptoolkit.permission.testing.FakePermissionController
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController

private val controller = FakePermissionController(PermissionStatus.Denied(explainFirst = true))

private lateinit var flow: PermissionRequestFlow
private lateinit var scope: CoroutineScope
private var request: PermissionExplanationRequest? = null

internal class FlowActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            flow = rememberPermissionRequestFlow(CommonPermission.Camera, controller)
            scope = rememberCoroutineScope()
            PermissionExplanationHost(flow) { asked ->
                DisposableEffect(asked) {
                    request = asked
                    onDispose { request = null }
                }
            }
        }
    }
}

/** A real activity recreation, through the saved instance state, with an explanation on screen. */
@RunWith(RobolectricTestRunner::class)
class ActivityRecreationTest {

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `an explanation survives an activity recreation`() {
        val activity: ActivityController<FlowActivity> =
            Robolectric.buildActivity(FlowActivity::class.java).setup()
        idle()
        scope.launch { flow.start() }
        idle()
        val before: PermissionRequestFlow = flow

        activity.recreate()
        idle()

        assertNotSame(before, flow)
        assertEquals(
            PermissionFlowState.AwaitingExplanation(ExplanationMoment.AfterRefusal, ExplanationNext.SystemDialog),
            flow.state.value,
        )
        request!!.accept()
        idle()
        assertEquals(PermissionFlowState.Granted, flow.state.value)
        activity.close()
    }
}
