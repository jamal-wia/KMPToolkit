package io.github.jamal_wia.kmptoolkit.permission.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.jamal_wia.kmptoolkit.permission.PermissionController
import io.github.jamal_wia.kmptoolkit.permission.RequestSurface
import io.github.jamal_wia.kmptoolkit.permission.canPrompt
import io.github.jamal_wia.kmptoolkit.permission.testing.FakePermissionController
import kotlinx.coroutines.CompletableDeferred
import io.github.jamal_wia.kmptoolkit.permission.Permission
import io.github.jamal_wia.kmptoolkit.permission.PermissionStatus

/** A composition that can be torn down and built again from what it saved, with a lifecycle of its own. */
internal class TestHost : LifecycleOwner {
    private val registryOfLifecycle: LifecycleRegistry = LifecycleRegistry.createUnsafe(this)
    override val lifecycle: Lifecycle get() = registryOfLifecycle

    var saveable: SaveableStateRegistry = SaveableStateRegistry(restoredValues = null) { true }
        private set
    var shown: Boolean by mutableStateOf(true)

    fun handle(event: Lifecycle.Event) {
        registryOfLifecycle.handleLifecycleEvent(event)
    }

    fun restoreFrom(values: Map<String, List<Any?>>) {
        saveable = SaveableStateRegistry(restoredValues = values) { true }
    }

    @Composable
    fun Content(content: @Composable () -> Unit) {
        if (shown) {
            CompositionLocalProvider(
                LocalSaveableStateRegistry provides saveable,
                LocalLifecycleOwner provides this,
                content = content,
            )
        }
    }
}

/** Saves, throws the composition away and builds it again, as a recreated activity does. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.recreate(host: TestHost) {
    val saved: Map<String, List<Any?>> = runOnIdle { host.saveable.performSave() }
    runOnIdle { host.shown = false }
    waitForIdle()
    runOnIdle {
        host.restoreFrom(saved)
        host.shown = true
    }
    waitForIdle()
}

/** An Android runtime dialog permission after "Ask every time": its dialog is answered through [answer]. */
internal class AskEveryTimeController(
    private val delegate: FakePermissionController,
) : PermissionController by delegate {
    val answer: CompletableDeferred<PermissionStatus> = CompletableDeferred()
    var requests: Int = 0
        private set

    override fun mayPromptWhenPermanentlyDenied(permission: Permission): Boolean = true

    override suspend fun request(permission: Permission): PermissionStatus {
        requests++
        val status: PermissionStatus = answer.await()
        delegate.setStatus(permission, status)
        return status
    }
}

/** A controller whose requests leave the app for a system screen. */
internal class SystemScreenController(delegate: PermissionController) : PermissionController by delegate {
    override fun requestSurface(permission: Permission, status: PermissionStatus): RequestSurface =
        if (status.canPrompt) RequestSurface.SystemScreen else RequestSurface.None
}
