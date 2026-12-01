package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 1, unit B, character catalogue. Platform notes, "Threading": the teardown thread of an engine is
 * "gone after 5 s idle", and "Known limits" promise no growth otherwise. A hundred create, failed prepare, release
 * cycles must leave the number of the engine's threads at the level it had before, within a bounded wait (observed
 * value, not a sleep). Control: the count did rise while the players were alive or idle.
 */
class VlcChurnThreadsAdvB1Test {

    private fun engineThreads(): Int = Thread.getAllStackTraces().keys.count {
        it.isAlive && it.name.startsWith("kmptoolkit-vlcj")
    }

    @Test
    fun `churned players leave no engine threads behind once idle`() {
        val before: Int = engineThreads()
        var peak: Int = before
        repeat(CYCLES) {
            val player: AudioPlayer = createVlcjAudioPlayer()
            runBlocking { withTimeout(HANG_MS) { player.prepare(AudioSource.Remote("https://example.invalid/b1-churn.mp3")) } }
            player.release()
            peak = maxOf(peak, engineThreads())
        }
        assertTrue(peak > before, "control: the churn did start engine threads (peak=$peak before=$before)")
        val step = CountDownLatch(1)
        var after: Int = engineThreads()
        repeat((SETTLE_BOUND_MS / STEP_MS).toInt()) {
            if (after <= before) return@repeat
            step.await(STEP_MS, TimeUnit.MILLISECONDS)
            after = engineThreads()
        }
        assertTrue(after <= before, "engine threads before=$before peak=$peak after=$after")
    }

    private companion object {
        const val CYCLES: Int = 100
        const val SETTLE_BOUND_MS: Long = 30_000L
        const val STEP_MS: Long = 200L
    }
}
