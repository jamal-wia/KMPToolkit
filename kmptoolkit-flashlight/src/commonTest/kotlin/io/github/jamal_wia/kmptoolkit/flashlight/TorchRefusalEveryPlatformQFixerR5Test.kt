package io.github.jamal_wia.kmptoolkit.flashlight

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** A refusal of a type no adapter lists (stands in for the platform's own exception types). */
private class PlatformRefusal(message: String) : Exception(message)

/**
 * Unit Q round 5 fixer: the [Flashlight] contract says neither `start` nor `stop` throws, whatever exception the platform
 * switch raises (not only the ones one adapter knows). The blink loop is shared by every platform, so the guarantee is
 * pinned here once, for any exception type.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TorchRefusalEveryPlatformQFixerR5Test {

    private val refusals: List<Exception> = listOf(
        PlatformRefusal("refused"),
        IllegalStateException("refused"),
        UnsupportedOperationException("refused"),
        IllegalArgumentException("refused"),
        RuntimeException("refused"),
    )

    @Test
    fun stopNeverThrowsWhateverTheSwitchRaisesAndStillInstallsItsSwitchOff() = runTest {
        for (refusal: Exception in refusals) {
            var calls = 0
            val blinker = TorchBlinker(backgroundScope) { _: Boolean -> calls++; throw refusal }
            blinker.stop()
            runCurrent()
            assertEquals(2, calls, "stop asks once at once and once from its job (${refusal::class.simpleName})")
        }
    }

    @Test
    fun aRefusedSwitchDoesNotEndTheBlinkLoop() = runTest {
        for (refusal: Exception in refusals) {
            var calls = 0
            val blinker = TorchBlinker(backgroundScope) { _: Boolean -> calls++; throw refusal }
            blinker.start(FlashPattern.Blink)
            runCurrent()
            assertTrue(blinker.isBlinking, "the loop survived its first refusal (${refusal::class.simpleName})")
            advanceTimeBy(FlashPattern.Blink.on + FlashPattern.Blink.off)
            runCurrent()
            assertTrue(calls >= 3, "the loop kept asking every cycle: $calls calls (${refusal::class.simpleName})")
            blinker.stop()
            runCurrent()
        }
    }

    @Test
    fun aRefusedLightingStillLetsAStopCancelTheLoop() = runTest {
        var refuse = true
        val switches: MutableList<Boolean> = mutableListOf()
        val blinker = TorchBlinker(backgroundScope) { on: Boolean ->
            if (refuse) throw PlatformRefusal("refused")
            switches += on
        }
        blinker.start(FlashPattern.Blink)
        runCurrent()
        refuse = false
        blinker.stop()
        runCurrent()
        assertTrue(!blinker.isBlinking, "stop reached its install and cancelled the loop")
        assertEquals(false, switches.lastOrNull(), "and the torch ends dark")
    }
}
