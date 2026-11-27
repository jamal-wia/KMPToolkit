package io.github.jamal_wia.kmptoolkit.flashlight

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit Q round 5 breaker (catalogue, flashlight rows FL-1 and FL-2). Contract (the [TorchBlinker] KDoc): "[TorchBlinker.stop]
 * ends dark. It switches the torch off at once, and again once the loop it cancelled has finished". The second switch-off
 * rides on a job, which a busy or parked dispatcher delays; the first is what makes the torch dark now, on the caller's thread.
 * Found as a surviving hand mutant (stop without its immediate switch-off passed every earlier test).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TorchStopAtOnceQBreakerR5Test {

    @Test
    fun stopSwitchesTheTorchOffBeforeItReturnsWithoutWaitingForAnyJob() = runTest {
        val switches: MutableList<Boolean> = mutableListOf()
        val blinker = TorchBlinker(backgroundScope) { on: Boolean -> switches += on }

        blinker.start(FlashPattern.Blink)
        runCurrent()
        assertEquals(listOf(true), switches, "control: the loop lit the torch, so a dark torch after stop is stop's doing")

        blinker.stop()

        // No runCurrent: the scheduler has not run a single job since stop was called.
        assertEquals(listOf(true, false), switches, "stop returned with the torch still lit; the switch-off waited for a job")
    }

    @Test
    fun aSecondStopAgainSwitchesTheTorchOffAtOnce() = runTest {
        val switches: MutableList<Boolean> = mutableListOf()
        val blinker = TorchBlinker(backgroundScope) { on: Boolean -> switches += on }
        blinker.stop()
        assertEquals(listOf(false), switches, "stop with nothing running switches the torch off at once")
        blinker.stop()
        assertEquals(listOf(false, false), switches, "a repeated stop is still immediate (control: it is counted, not deduplicated)")
        runCurrent()
        assertEquals(listOf(false, false, false, false), switches, "and each stop's job switches off once more")
    }
}
