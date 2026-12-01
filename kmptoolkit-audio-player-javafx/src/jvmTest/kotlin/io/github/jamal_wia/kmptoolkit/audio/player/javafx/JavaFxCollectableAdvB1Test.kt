package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 1, unit B, character catalogue. A released player must not stay reachable through its engine, the
 * bridge forwarder or an engine thread (the engine artifacts own long-lived threads and a probe cache). Control: the
 * same player is still reachable while it is held, so the weak reference can only clear because of the release.
 */
class JavaFxCollectableAdvB1Test {

    private fun usedAndReleased(): Pair<WeakReference<AudioPlayer>, AudioPlayer> {
        val player: AudioPlayer = createJavaFxAudioPlayer()
        runBlocking { withTimeout(HANG_MS) { player.prepare(AudioSource.File("/nonexistent/kmptoolkit/b1-collect.mp3")) } }
        player.release()
        return WeakReference(player) to player
    }

    private fun usedAndReleasedWeakOnly(): WeakReference<AudioPlayer> = usedAndReleased().first

    private fun collectAttempts(ref: WeakReference<AudioPlayer>): Boolean {
        val step = CountDownLatch(1)
        repeat(GC_ATTEMPTS) {
            if (ref.get() == null) return true
            System.gc()
            step.await(GC_STEP_MS, TimeUnit.MILLISECONDS)
        }
        return ref.get() == null
    }

    @Test
    fun `a released player is garbage collected and a held one is not`() {
        val (heldRef, held) = usedAndReleased()
        System.gc()
        assertNotNull(heldRef.get(), "control: a player we still hold must stay")
        val weak: WeakReference<AudioPlayer> = usedAndReleasedWeakOnly()
        val collected: Boolean = collectAttempts(weak)
        assertNull(if (collected) null else weak.get(), "a released player is still reachable after $GC_ATTEMPTS collections")
        assertNotNull(held, "keeps the control reference alive until here")
    }

    private companion object {
        const val GC_ATTEMPTS: Int = 100
        const val GC_STEP_MS: Long = 100L
    }
}
