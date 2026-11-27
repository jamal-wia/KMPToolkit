package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.lang.ref.WeakReference
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Runs inside a class loader that cannot see OpenJFX (see [NoJavaFxChurnAdvB4Test]): five hundred players are created,
 * asked to prepare an asset and released. Sentence: the engine's `release()`/`dispose()` frees what it holds ("threads
 * and listeners after release"): the live thread count does not grow with the number of players, no `kmptoolkit-*`
 * thread outlives its player, and a released player is collectable.
 */
internal class NoJavaFxChurnAdvB4Scenario : Callable<String> {

    private fun kmptoolkitThreads(): Int = Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("kmptoolkit") }

    private fun liveThreads(): Int = Thread.getAllStackTraces().keys.count { it.isAlive }

    private fun settle() {
        val step = CountDownLatch(1)
        repeat(20) {
            System.gc()
            step.await(25, TimeUnit.MILLISECONDS)
        }
    }

    private fun cycle(keep: MutableList<AudioPlayer>? = null): WeakReference<AudioPlayer> {
        val player: AudioPlayer = createJavaFxAudioPlayer()
        keep?.add(player)
        runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.Asset(ASSET)) } }
        check(player.stateFlow.value is PlayerState.Error) { "control: prepare must fail without OpenJFX: ${player.stateFlow.value}" }
        player.release()
        return WeakReference(player)
    }

    override fun call(): String {
        repeat(WARMUP) { cycle() }
        settle()
        val threadsBefore: Int = liveThreads()
        val ownBefore: Int = kmptoolkitThreads()
        val references: MutableList<WeakReference<AudioPlayer>> = mutableListOf()
        repeat(CYCLES) { references += cycle() }
        // Controls: a player this scenario keeps is not collected, and a leaked thread of that name is counted.
        val kept: MutableList<AudioPlayer> = mutableListOf()
        val keptReference: WeakReference<AudioPlayer> = cycle(kept)
        val parked = CountDownLatch(1)
        val leaked = Thread({ parked.await(BOUND_MS, TimeUnit.MILLISECONDS) }, "kmptoolkit-control-b4")
        leaked.isDaemon = true
        leaked.start()
        settle()
        val controlThreads: Int = kmptoolkitThreads()
        parked.countDown()
        leaked.join(BOUND_MS)
        if (keptReference.get() == null || kept.isEmpty()) return "control: a player held by the scenario was collected"
        if (controlThreads < ownBefore + 1) return "control: the leaked control thread was not counted"
        settle()
        val threadsAfter: Int = liveThreads()
        val ownAfter: Int = kmptoolkitThreads()
        val collected: Int = references.count { it.get() == null }
        return when {
            threadsAfter > threadsBefore + SLACK -> "threads grew with the players: $threadsBefore -> $threadsAfter after $CYCLES cycles"
            ownAfter > ownBefore + SLACK -> "kmptoolkit threads grew: $ownBefore -> $ownAfter after $CYCLES cycles"
            collected < CYCLES - SLACK -> "only $collected of $CYCLES released players were collected"
            else -> PASSED
        }
    }

    companion object {
        const val PASSED: String = "passed"
        const val ASSET: String = "tone-440hz-1s.mp3"
        const val BOUND_MS: Long = 10_000L
        const val WARMUP: Int = 20
        const val CYCLES: Int = 500
        const val SLACK: Int = 5
    }
}
