package io.github.jamal_wia.kmptoolkit.permission.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import io.github.jamal_wia.kmptoolkit.permission.ExplanationMoment
import io.github.jamal_wia.kmptoolkit.permission.ExplanationNext
import io.github.jamal_wia.kmptoolkit.permission.Permission
import io.github.jamal_wia.kmptoolkit.permission.PermissionFlowState
import io.github.jamal_wia.kmptoolkit.permission.PermissionRequestFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Calls [content] while [flow] is in [PermissionFlowState.AwaitingExplanation], and nothing otherwise.
 *
 * [content] draws your own explanation (a dialog, a sheet, a screen) for
 * [PermissionExplanationRequest.moment] and reports the answer with
 * [PermissionExplanationRequest.accept] or [PermissionExplanationRequest.decline].
 *
 * @param flow the flow to explain for; it may be owned by this composition or by a `ViewModel`.
 * @param scope where [PermissionRequestFlow.explanationAccepted] runs, including the system request it
 *   makes: the scope that owns the flow, such as `viewModelScope`, or the default, which lives as long
 *   as this call stays in the composition. Pass the owner's scope for a flow owned by a `ViewModel`:
 *   the default is cancelled by an activity recreation, which abandons the request. An exception a
 *   controller of your own throws from the request goes to this scope's `CoroutineExceptionHandler`;
 *   the library's controllers do not throw.
 * @param content the explanation.
 */
@Composable
public fun PermissionExplanationHost(
    flow: PermissionRequestFlow,
    scope: CoroutineScope = rememberCoroutineScope(),
    content: @Composable (PermissionExplanationRequest) -> Unit,
) {
    // Keyed, so that the first frame of another flow does not show the state of the previous one.
    key(flow) {
        val state: State<PermissionFlowState> = flow.state.collectAsState()
        val asked: PermissionFlowState.AwaitingExplanation? =
            state.value as? PermissionFlowState.AwaitingExplanation
        if (asked != null) {
            val request: PermissionExplanationRequest =
                remember(asked, scope) { PermissionExplanationRequest(flow, asked, scope) }
            content(request)
        }
    }
}

/**
 * One explanation a [PermissionRequestFlow] is waiting for, given to the content of a
 * [PermissionExplanationHost].
 *
 * The first answer counts: a double tap, or a dismiss that follows a confirm, does nothing more. So
 * does an answer that arrives after the flow has moved on to another state.
 */
@Stable
public class PermissionExplanationRequest internal constructor(
    private val flow: PermissionRequestFlow,
    private val asked: PermissionFlowState.AwaitingExplanation,
    private val scope: CoroutineScope,
) {
    private val accepting: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /** The permission being asked for. */
    public val permission: Permission get() = flow.permission

    /** Why the flow stopped. */
    public val moment: ExplanationMoment get() = asked.moment

    /** What [accept] will do, to label the button. */
    public val next: ExplanationNext get() = asked.next

    /** The user agreed: calls [PermissionRequestFlow.explanationAccepted]. */
    public fun accept() {
        if (flow.state.value != asked || !accepting.compareAndSet(expect = false, update = true)) return
        scope.launch { flow.explanationAccepted() }.invokeOnCompletion { accepting.value = false }
    }

    /** The user declined: calls [PermissionRequestFlow.explanationDeclined]. */
    public fun decline() {
        if (accepting.value || flow.state.value != asked) return
        flow.explanationDeclined()
    }
}
