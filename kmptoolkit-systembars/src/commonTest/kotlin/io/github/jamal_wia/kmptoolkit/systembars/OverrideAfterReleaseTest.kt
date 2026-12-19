package io.github.jamal_wia.kmptoolkit.systembars

import kotlin.test.Test
import kotlin.test.assertEquals

/** A handle taken before a controller release stays dead. */
class OverrideAfterReleaseTest {

    @Test
    fun `a handle taken before the controller release can neither update nor resurrect a layer`() {
        val controller = RecordingSystemBarsController()
        val handle: SystemBarsOverrideHandle = controller.applyOverride(
            SystemBarsOverride(visibility = SystemBarsVisibility.Immersive),
        )
        controller.release()
        val appliedBefore: Int = controller.applied.size

        handle.update(SystemBarsOverride(statusBarIcons = SystemBarIconStyle.LightIcons))
        handle.release()

        assertEquals(0, controller.activeOverrideCount)
        assertEquals(SystemBarsConfig(), controller.currentConfig)
        assertEquals(appliedBefore, controller.applied.size, "a dead handle reached the platform")
    }
}
