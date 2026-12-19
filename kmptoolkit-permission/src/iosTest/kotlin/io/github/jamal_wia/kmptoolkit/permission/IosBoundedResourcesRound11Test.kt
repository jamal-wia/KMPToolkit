@file:OptIn(ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class, ToolkitInternalApi::class, NativeRuntimeApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package io.github.jamal_wia.kmptoolkit.permission

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.logging.NoopLogger
import kotlin.native.ref.WeakReference
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Round 11, bounded resources on iOS: a controller observed, requested and cancelled with its prompt up leaves no
 * listener on its port and is collectable once dropped; the warn-once set of one controller stays at the number of
 * distinct purpose strings when a status is read again.
 */
class IosBoundedResourcesRound11Test {

    private val entries: List<Permission> = CommonPermission.entries + IosPermission.entries

    private fun TestScope.observedAndCancelled(): WeakReference<IosPermissionController> {
        val port = ChaosIosAuthorizationPort()
        val controller = IosPermissionController(NoopLogger, IosPermissionOptions(), { true }, port)
        val observers: List<Job> = entries.map { entry -> launch { controller.observe(entry).collect { } } }
        runCurrent()
        port.hold.value = true
        val requests: List<Job> = listOf(CommonPermission.Camera, CommonPermission.Microphone).map { entry ->
            launch { controller.request(entry) }
        }
        runCurrent()
        requests.forEach { it.cancel() }
        observers.forEach { it.cancel() }
        runCurrent()
        assertEquals(0, port.liveListeners, "a listener outlived its observer")
        return WeakReference(controller)
    }

    @Test
    fun `a controller observed and cancelled with a prompt up leaves nothing registered and is collectable`() = runTest {
        val weak: WeakReference<IosPermissionController> = observedAndCancelled()
        GC.collect()
        GC.collect()
        assertNull(weak.value, "the dropped controller is still reachable")
    }

    @Test
    fun `one controller reading every entry twice with every purpose string missing reports each key once`() = runTest {
        val logger = ListLogger()
        val controller = IosPermissionController(logger, IosPermissionOptions(), { false }, ChaosIosAuthorizationPort())
        repeat(2) { entries.forEach { controller.check(it) } }
        val distinct: Int = logger.messages.toSet().size
        assertEquals(distinct, logger.messages.size, "a missing purpose string was reported more than once")
        assertEquals(true, logger.messages.size <= entries.size, "more warnings than entries: ${logger.messages.size}")
    }
}
