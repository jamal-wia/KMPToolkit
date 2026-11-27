package io.github.jamal_wia.kmptoolkit.systembars

import io.github.jamal_wia.kmptoolkit.core.IdleTimerHold
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The last call to `setKeepScreenOn` decides, also when it is made from inside the take or the give-back of
 * the controller's own hold (an observer of `idleTimerDisabled` runs there).
 */
@OptIn(ToolkitInternalApi::class)
class IosWakeLockReentrantCallTest {

    private var live: Int = 0
    private var taken: Int = 0
    private var duringTake: (() -> Unit)? = null
    private var duringGiveBack: (() -> Unit)? = null

    private val controller: IOSScreenWakeLockController = IOSScreenWakeLockController(
        acquireHold = {
            live++
            taken++
            duringTake.also { duringTake = null }?.invoke()
            object : IdleTimerHold {
                override fun release() {
                    live--
                    duringGiveBack.also { duringGiveBack = null }?.invoke()
                }
            }
        },
        isMainThread = { true },
        postToMain = { block -> block() },
    )

    @Test
    fun `a release made while the hold is being taken wins`() {
        duringTake = { controller.setKeepScreenOn(false) }

        controller.setKeepScreenOn(true)

        assertEquals(listOf(1, 0), listOf(taken, live))
    }

    @Test
    fun `a hold made while the hold is being given back wins`() {
        controller.setKeepScreenOn(true)
        duringGiveBack = { controller.setKeepScreenOn(true) }

        controller.setKeepScreenOn(false)

        assertEquals(listOf(2, 1), listOf(taken, live))
    }
}
