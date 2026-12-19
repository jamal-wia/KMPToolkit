package io.github.jamal_wia.kmptoolkit.permission.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.jamal_wia.kmptoolkit.permission.ExplanationPolicy
import io.github.jamal_wia.kmptoolkit.permission.Permission
import io.github.jamal_wia.kmptoolkit.permission.PermissionController
import io.github.jamal_wia.kmptoolkit.permission.PermissionFlowState
import io.github.jamal_wia.kmptoolkit.permission.PermissionRequestFlow
import io.github.jamal_wia.kmptoolkit.permission.toSavedString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * A [PermissionRequestFlow] scoped to this composition.
 *
 * Its state is saved with the composition (`rememberSaveable`), so it survives an Android activity
 * recreation and process death: the saved state is put back with [PermissionRequestFlow.restore] and
 * checked against the system with [PermissionRequestFlow.refresh]. What can be restored is what the
 * host of the composition saves; a Compose Multiplatform application on iOS does not restore it after a
 * relaunch, so the flow starts at [PermissionFlowState.Idle] there.
 *
 * A change of [permission] gives a new flow at [PermissionFlowState.Idle]. A change of [controller],
 * [policy] or [requiresFullAccess] gives a new flow restored from the state of the previous one, so
 * pass the same [controller] instance on every recomposition. While the previous flow is in
 * [PermissionFlowState.Requesting] it is still the one returned, and the new one is built from what the
 * answer made of it. A [PermissionRequestFlow.start] that has not reached the system UI when the new
 * flow is built finishes on the previous one.
 *
 * A request started by [PermissionRequestFlow.start] belongs to the coroutine that called it. Start it
 * in a scope that lives as long as this composition, such as `rememberCoroutineScope()`. A flow that
 * must outlive the composition belongs in a `ViewModel` instead, with [PermissionExplanationHost].
 *
 * @param permission the permission the flow is about.
 * @param controller the platform engine it drives.
 * @param policy which moments stop for an explanation.
 * @param requiresFullAccess whether a limited grant is not enough.
 * @param refreshOnResume whether to call [PermissionRequestFlow.refresh] every time the lifecycle of
 *   this composition resumes, which covers the return from a system screen. A composition that is
 *   already resumed reads the system at once, so a permission already held makes a new flow
 *   [PermissionFlowState.Granted] without [PermissionRequestFlow.start]. A restored flow is refreshed
 *   even when this is `false`.
 */
@Composable
public fun rememberPermissionRequestFlow(
    permission: Permission,
    controller: PermissionController,
    policy: ExplanationPolicy = ExplanationPolicy(),
    requiresFullAccess: Boolean = false,
    refreshOnResume: Boolean = true,
): PermissionRequestFlow {
    val saver: Saver<FlowHolder, Any> = remember(permission.id) { flowHolderSaver(permission.id) }
    val holder: FlowHolder = rememberSaveable(permission.id, saver = saver) { FlowHolder(restored = null) }
    val applied: BuiltFlow? = holder.applied
    // A flow with the system UI up keeps its place until the answer is in: the request maps it, and the
    // caller of start() and the screen stay on one flow.
    val isWaiting: Boolean = applied != null &&
        !applied.isBuiltFrom(permission, controller, policy, requiresFullAccess) &&
        isRequesting(applied.flow)
    val built: BuiltFlow = remember(holder, permission, controller, policy, requiresFullAccess, isWaiting) {
        if (applied != null &&
            (isWaiting || applied.isBuiltFrom(permission, controller, policy, requiresFullAccess))
        ) {
            applied
        } else {
            val carried: PermissionFlowState? = holder.current
            val flow = PermissionRequestFlow(permission, controller, policy, requiresFullAccess)
            if (carried != null) flow.restore(carried)
            BuiltFlow(flow, controller, isRestored = carried != null && carried != PermissionFlowState.Idle)
        }
    }
    // Only a composition that was applied may replace the flow whose state gets saved.
    SideEffect { holder.applied = built }

    if (refreshOnResume) {
        val scope: CoroutineScope = rememberCoroutineScope()
        // Keyed by the flow, and run at once when already resumed: a rebuilt flow is refreshed too.
        LifecycleResumeEffect(built) {
            val refresh: Job = scope.launch { built.flow.refresh() }
            onPauseOrDispose { refresh.cancel() }
        }
    } else if (built.isRestored) {
        LaunchedEffect(built) { built.flow.refresh() }
    }
    return built.flow
}

/** Observes [flow] so that the composition runs again when its system UI is gone. */
@Composable
private fun isRequesting(flow: PermissionRequestFlow): Boolean = key(flow) {
    flow.state.collectAsState().value is PermissionFlowState.Requesting
}

private class BuiltFlow(
    val flow: PermissionRequestFlow,
    private val controller: PermissionController,
    val isRestored: Boolean,
) {
    fun isBuiltFrom(
        permission: Permission,
        controller: PermissionController,
        policy: ExplanationPolicy,
        requiresFullAccess: Boolean,
    ): Boolean = flow.permission == permission && this.controller == controller &&
        flow.policy == policy && flow.requiresFullAccess == requiresFullAccess
}

/** What outlives a rebuilt flow: the saved state until there is a flow, then that flow. */
private class FlowHolder(private val restored: PermissionFlowState?) {
    var applied: BuiltFlow? = null

    val current: PermissionFlowState?
        get() = applied?.flow?.state?.value ?: restored
}

/** The permission id is saved along, so that a state is never put into a flow of another permission. */
private fun flowHolderSaver(permissionId: String): Saver<FlowHolder, Any> = Saver(
    save = { holder: FlowHolder ->
        holder.current?.let { state: PermissionFlowState -> arrayListOf(permissionId, state.toSavedString()) }
    },
    restore = { saved: Any ->
        val entries: List<*>? = saved as? List<*>
        if (entries != null && entries.size == 2 && entries[0] == permissionId) {
            FlowHolder((entries[1] as? String)?.let(PermissionFlowState::fromSavedString))
        } else {
            null
        }
    },
)
