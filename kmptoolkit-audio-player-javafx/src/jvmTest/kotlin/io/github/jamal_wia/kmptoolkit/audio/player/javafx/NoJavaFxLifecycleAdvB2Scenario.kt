package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Runs inside a class loader that cannot see OpenJFX (see [NoJavaFxLifecycleAdvB2Test]): eight players on eight threads,
 * each driven by a seeded random call sequence (prepare of every source kind, unload, transport calls, a prepare racing
 * unload or release). Contract: JavaFX Media is unavailable, so no state is ever Ready, Playing or Paused; every load
 * failure is one of the documented types; a released player answers `prepare` with its one
 * `AudioPlayerReleasedException`; nothing hangs.
 */
internal class NoJavaFxLifecycleAdvB2Scenario : Callable<String> {

    override fun call(): String {
        val directory: File = Files.createTempDirectory("kmptoolkit-b2-javafx-").toFile()
        val report: MutableList<String> = CopyOnWriteArrayList()
        try {
            val jar = File(directory, "assets.jar")
            JarOutputStream(jar.outputStream()).use { out: JarOutputStream ->
                out.putNextEntry(JarEntry("chaos/a.mp3"))
                out.write(ByteArray(512) { 1 })
                out.closeEntry()
            }
            URLClassLoader(arrayOf(jar.toURI().toURL()), null).use { assets: URLClassLoader ->
                val start = CountDownLatch(1)
                val threads: List<Thread> = (0 until THREADS).map { index: Int ->
                    Thread { run(index, assets, start, report) }.also { thread: Thread ->
                        thread.isDaemon = true
                        thread.start()
                    }
                }
                start.countDown()
                threads.forEach { it.join(BOUND_MS) }
                if (threads.any { it.isAlive }) report += "a chaos thread hangs"
            }
        } finally {
            directory.deleteRecursively()
        }
        return if (report.isEmpty()) PASSED else report.joinToString("; ")
    }

    private fun run(index: Int, assets: ClassLoader, start: CountDownLatch, report: MutableList<String>) {
        val seed: Long = 5_000L + index
        val random = Random(seed)
        try {
            start.await(BOUND_MS, TimeUnit.MILLISECONDS)
            val player: AudioPlayer = createJavaFxAudioPlayer(classLoader = assets, assetDirectories = listOf("chaos"))
            var released = false
            var sawUnavailable = false
            try {
                // The control does not depend on what the racing calls leave behind at the moment of a sample: one
                // prepare with nothing racing must reach the engine and meet its missing runtime.
                val probe: AudioPlayer = createJavaFxAudioPlayer(classLoader = assets, assetDirectories = listOf("chaos"))
                try {
                    prepare(probe, AudioSource.Asset("a.mp3"))
                    val probed: PlayerState = probe.stateFlow.value
                    if (probed is PlayerState.Error && probed.cause is JavaFxAudioPlayerException.RuntimeUnavailable) sawUnavailable = true
                } finally {
                    probe.release()
                }
                repeat(STEPS) { step: Int ->
                    val label = "seed=$seed step=$step"
                    when (random.nextInt(0, 14)) {
                        in 0..2 -> prepare(player, AudioSource.Asset("a.mp3"))
                        3 -> prepare(player, AudioSource.Asset("missing.mp3"))
                        4 -> prepare(player, AudioSource.File("/no/such/b2.mp3"))
                        5 -> prepare(player, AudioSource.Remote("https://example.invalid/b2.mp3"))
                        6 -> player.unload()
                        7 -> {
                            player.play(); player.pause(); player.seekTo(random.nextLong(0, 9_000)); player.setPlaybackSpeed(2f)
                        }
                        in 8..12 -> {
                            val spins: Int = random.nextInt(0, 200)
                            val racer = Thread {
                                repeat(spins) { Thread.yield() }
                                player.unload()
                            }
                            racer.isDaemon = true
                            racer.start()
                            prepare(player, AudioSource.Asset("a.mp3"))
                            racer.join(BOUND_MS)
                            if (racer.isAlive) report += "$label: racing unload hangs"
                        }
                        else -> {
                            val racer = Thread { player.release() }
                            racer.isDaemon = true
                            racer.start()
                            prepare(player, AudioSource.Asset("a.mp3"))
                            racer.join(BOUND_MS)
                            released = true
                        }
                    }
                    val state: PlayerState = player.stateFlow.value
                    if (state is PlayerState.Ready || state is PlayerState.Playing || state is PlayerState.Paused) {
                        report += "$label: reached $state without OpenJFX"
                    }
                    if (state is PlayerState.Error) {
                        val cause: Throwable? = state.cause
                        val allowed: Boolean = cause is JavaFxAudioPlayerException.RuntimeUnavailable ||
                            cause is java.io.FileNotFoundException || cause is IllegalArgumentException ||
                            cause is AudioPlayerReleasedException
                        if (!allowed) report += "$label: untyped failure $cause"
                        if (cause is JavaFxAudioPlayerException.RuntimeUnavailable) sawUnavailable = true
                    }
                    if (released && state != PlayerState.Idle && state !is PlayerState.Error) {
                        report += "$label: released player is $state"
                    }
                }
                if (!sawUnavailable) report += "seed=$seed: control: RuntimeUnavailable was never observed, the chaos did not reach the engine"
                player.release()
                prepare(player, AudioSource.Asset("a.mp3"))
                val first: PlayerState = player.stateFlow.value
                prepare(player, AudioSource.File("/no/such/b2.mp3"))
                if (first !is PlayerState.Error || first.cause !is AudioPlayerReleasedException) {
                    report += "seed=$seed: released player answered $first"
                }
                if (player.stateFlow.value !== first) report += "seed=$seed: the released error is not the same instance"
            } finally {
                player.release()
            }
        } catch (t: Throwable) {
            report += "seed=$seed: $t"
        }
    }

    private fun prepare(player: AudioPlayer, source: AudioSource) {
        runBlocking {
            withTimeout(BOUND_MS) {
                val job: Job = launch(Dispatchers.Default) { player.prepare(source) }
                job.join()
            }
        }
    }

    companion object {
        const val PASSED: String = "passed"
        private const val THREADS: Int = 8
        private const val STEPS: Int = 30
        private const val BOUND_MS: Long = 20_000L
    }
}
