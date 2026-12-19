package io.github.jamal_wia.kmptoolkit.systembars

import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The controller's state transitions when two writers overlap.
 *
 * System-bar state has several writers by construction (a theme that follows the OS, a screen
 * entering fullscreen, a coroutine reacting to a network event). The failure this guards against is a
 * lost axis, where two writers each read the same state, each write their own half of it, and one half
 * silently disappears. The competing write is landed at an exact point: right after the first writer's
 * read of the state and before its write.
 */
class SystemBarsControllerConcurrencyTest {

    private lateinit var flow: HookedFlow<LayeredSystemBarsController.Layers>

    private val controller = RecordingSystemBarsController(
        initialConfig = SystemBarsConfig.ForLightBackground,
        createLayersFlow = { initial: LayeredSystemBarsController.Layers ->
            HookedFlow(MutableStateFlow(initial)).also { flow = it }
        },
    )

    @Test
    fun `two writers updating different axes of the base lose neither`() {
        flow.afterNextRead = {
            controller.updateBaseConfig { base -> base.copy(navigationBarIcons = SystemBarIconStyle.LightIcons) }
        }

        controller.updateBaseConfig { base -> base.copy(statusBarIcons = SystemBarIconStyle.LightIcons) }

        assertEquals(
            SystemBarsConfig.ForDarkBackground,
            controller.currentConfig,
            "both writers set their axis to LightIcons; a lost update leaves one of them dark",
        )
    }

    @Test
    fun `a base writer and an override writer do not lose each other's axis`() {
        lateinit var screen: SystemBarsOverrideHandle
        flow.afterNextRead = {
            screen = controller.applyOverride(SystemBarsOverride(statusBarIcons = SystemBarIconStyle.LightIcons))
        }

        controller.updateBaseConfig { base -> base.copy(navigationBarIcons = SystemBarIconStyle.LightIcons) }

        assertEquals(SystemBarsConfig.ForDarkBackground, controller.currentConfig)
        screen.release()
        assertEquals(0, controller.activeOverrideCount, "every override was released")
        assertEquals(
            SystemBarIconStyle.LightIcons,
            controller.currentConfig.navigationBarIcons,
            "the theme's axis must survive a screen pushing and dropping overrides beside it",
        )
        assertEquals(
            SystemBarIconStyle.DarkIcons,
            controller.currentConfig.statusBarIcons,
            "the released overrides must leave the base's status bar showing",
        )
    }

    @Test
    fun `concurrent pushes all land on the stack`() {
        val immersive = SystemBarsOverride(visibility = SystemBarsVisibility.Immersive)
        lateinit var competing: SystemBarsOverrideHandle
        flow.afterNextRead = { competing = controller.applyOverride(immersive) }

        val first: SystemBarsOverrideHandle = controller.applyOverride(immersive)

        // A push that read a stale stack and wrote it back would drop whatever landed in between.
        assertEquals(2, controller.activeOverrideCount)
        assertEquals(SystemBarsVisibility.Immersive, controller.currentConfig.visibility)

        // Every handle addresses a distinct layer: had two shared an id, the count could not reach zero.
        first.release()
        assertEquals(1, controller.activeOverrideCount)
        competing.release()
        assertEquals(0, controller.activeOverrideCount)
        assertEquals(SystemBarsConfig.ForLightBackground, controller.currentConfig)
    }

    @Test
    fun `concurrent releases of the same handle remove exactly one layer`() {
        val handle: SystemBarsOverrideHandle = controller.applyOverride(
            SystemBarsOverride(statusBarIcons = SystemBarIconStyle.LightIcons),
        )
        val other: SystemBarsOverrideHandle = controller.applyOverride(
            SystemBarsOverride(visibility = SystemBarsVisibility.Immersive),
        )
        flow.afterNextRead = { handle.release() }

        handle.release()

        assertEquals(1, controller.activeOverrideCount)
        assertEquals(SystemBarsVisibility.Immersive, controller.currentConfig.visibility)
        other.release()
        assertEquals(SystemBarsConfig.ForLightBackground, controller.currentConfig)
    }
}
