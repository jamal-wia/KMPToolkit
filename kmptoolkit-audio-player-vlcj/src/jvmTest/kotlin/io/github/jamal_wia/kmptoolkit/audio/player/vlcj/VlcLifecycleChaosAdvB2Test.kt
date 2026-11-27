package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 2, unit B, character lifecycle-chaos, through the real vlcj audio player where libVLC cannot be
 * used (a refused argument), so no machine needs VLC.
 *
 * Contract sentences (AudioPlayer KDoc): a released player is inert, `prepare` after release reports the same
 * `AudioPlayerReleasedException` error instance, after release the state is Idle; "A load is bounded by
 * `AudioPlayerLoadTimeoutException`" (loadTimeout); the engine of this module never makes a state the platform could not
 * reach (no libVLC: never Ready, Playing or Paused). Jar assets copied for VLC are temporary files that do not outlive
 * the failed load.
 */
class VlcLifecycleChaosAdvB2Test {

    private val extension: String = "b2leak7q"

    private fun tempDirectory(): File {
        val probe: File = Files.createTempFile("kmptoolkit-b2-probe-", ".tmp").toFile()
        val parent: File = probe.parentFile
        probe.delete()
        return parent
    }

    private fun leftovers(): List<String> =
        tempDirectory().list { _: File, name: String -> name.endsWith(".$extension") }?.toList().orEmpty()

    private fun buildAssetJar(directory: File): File {
        val jar = File(directory, "assets.jar")
        JarOutputStream(jar.outputStream()).use { out: JarOutputStream ->
            out.putNextEntry(JarEntry("chaos/a.$extension"))
            out.write(ByteArray(2048) { 1 })
            out.closeEntry()
        }
        return jar
    }

    /** Counts what the audio bridge and the video engine ask the loader for. */
    private class CountingLoader(jar: File) : URLClassLoader(arrayOf(jar.toURI().toURL()), null) {
        val lookups: AtomicInteger = AtomicInteger()
        override fun getResource(name: String): URL? {
            lookups.incrementAndGet()
            return super.getResource(name)
        }
    }

    private val reachable: Set<Class<out PlayerState>> =
        setOf(PlayerState.Ready::class.java, PlayerState.Playing::class.java, PlayerState.Paused::class.java)

    /**
     * Seeded random call sequences over one real player: loads of every source kind (asset in a jar, missing file, remote,
     * blank asset), unload, transport calls, a prepare racing unload or release from another thread, and release at a
     * random point. Without libVLC the player is never Ready, Playing or Paused; a released player answers `prepare` with
     * its one `AudioPlayerReleasedException` error and rests in Idle; the jar copies are all deleted at the end.
     */
    @Test
    fun `seeded lifecycle chaos never reaches a playing state and leaves no temporary copy`() {
        val directory: File = AudioClips.privateDirectory()
        try {
            val loader = CountingLoader(buildAssetJar(directory))
            for (seed: Long in listOf(11L, 2_026L, 1_127L)) {
                val random = Random(seed)
                val player: AudioPlayer = createVlcjAudioPlayer(
                    config = AudioPlayerConfig(loadTimeout = 10.seconds),
                    vlcArgs = listOf("--kmptoolkit-no-such-libvlc-option"),
                    classLoader = loader,
                    assetDirectories = listOf("chaos"),
                )
                var released = false
                var assetPrepares = 0
                val before: Int = loader.lookups.get()
                try {
                    repeat(STEPS) { step: Int ->
                        val label = "seed=$seed step=$step"
                        when (val op: Int = random.nextInt(0, 21)) {
                            in 0..3 -> {
                                if (!released) assetPrepares++
                                runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.Asset("a.$extension")) } }
                            }
                            in 4..5 -> runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.File("/no/such/b2.mp3")) } }
                            in 6..7 -> runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.Remote("http://localhost:9/b2.mp3")) } }
                            in 8..9 -> {
                                runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.Asset("//")) } }
                                if (!released) {
                                    val state: PlayerState = player.stateFlow.value
                                    assertIs<PlayerState.Error>(state, "$label: $state")
                                    assertIs<IllegalArgumentException>(state.cause, "$label: ${state.cause}")
                                }
                            }
                            in 10..11 -> player.unload()
                            in 12..13 -> {
                                player.play(); player.pause(); player.seekTo(random.nextLong(0, 5_000)); player.setPlaybackSpeed(1.5f)
                                player.stop()
                            }
                            else -> {
                                // a prepare racing unload (7) or release (8) from another thread
                                val spins: Int = random.nextInt(0, 200)
                                val started = CountDownLatch(1)
                                val racer = Thread {
                                    started.await(BOUND_MS, TimeUnit.MILLISECONDS)
                                    repeat(spins) { Thread.yield() }
                                    if (op != 20) player.unload() else player.release()
                                }
                                racer.isDaemon = true
                                racer.start()
                                runBlocking {
                                    withTimeout(BOUND_MS) {
                                        val job: Job = launch(Dispatchers.Default) { player.prepare(AudioSource.Asset("a.$extension")) }
                                        started.countDown()
                                        job.join()
                                    }
                                }
                                racer.join(BOUND_MS)
                                assertTrue(!racer.isAlive, "$label: the racing call hangs")
                                if (op == 20) released = true
                            }
                        }
                        val state: PlayerState = player.stateFlow.value
                        assertTrue(state.javaClass !in reachable, "$label: reached $state without libVLC")
                        if (released) {
                            assertTrue(state == PlayerState.Idle || state is PlayerState.Error, "$label: released player is $state")
                        }
                    }
                    player.release()
                    released = true
                    runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.Asset("a.$extension")) } }
                    val first: PlayerState = player.stateFlow.value
                    assertIs<PlayerState.Error>(first, "seed=$seed")
                    assertIs<AudioPlayerReleasedException>(first.cause, "seed=$seed")
                    runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.File("/no/such/b2.mp3")) } }
                    assertSame(first, player.stateFlow.value, "seed=$seed: a released player must repeat the same error instance")
                } finally {
                    player.release()
                }
                assertTrue(loader.lookups.get() > before || assetPrepares == 0, "seed=$seed: control: the loader was never asked")
            }
            assertTrue(loader.lookups.get() > 0, "control: asset lookups happened")
            assertEquals(emptyList(), leftovers(), "temporary asset copies outlived the failed loads")
        } finally {
            directory.deleteRecursively()
        }
    }

    /** A loader parked in `getResource` until [gate] opens. */
    private class ParkedLoader(
        private val interruptible: Boolean,
        val entered: CountDownLatch,
        val gate: CountDownLatch,
    ) : ClassLoader(null) {
        override fun getResource(name: String): URL? {
            entered.countDown()
            var interrupted = false
            var open = false
            var tries = 0
            while (!open && tries++ < 3) {
                try {
                    open = gate.await(BOUND_MS, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    if (interruptible) throw e
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
            return null
        }
    }

    private fun timeoutOutcome(interruptible: Boolean): Pair<Boolean, PlayerState> {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val player: AudioPlayer = createVlcjAudioPlayer(
            config = AudioPlayerConfig(loadTimeout = 400.milliseconds),
            classLoader = ParkedLoader(interruptible, entered, gate),
        )
        var returned = false
        try {
            runBlocking {
                val job: Job = launch(Dispatchers.Default) { player.prepare(AudioSource.Asset("parked.mp3")) }
                assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS), "the loader was never reached")
                returned = withTimeout(BOUND_MS) {
                    kotlinx.coroutines.withTimeoutOrNull(PROMPT_MS) { job.join(); true } ?: false
                }
            }
        } finally {
            gate.countDown()
        }
        val state: PlayerState = player.stateFlow.value
        player.release()
        return returned to state
    }

    /** Control: with an interruptible loader the 400 ms load bound ends the prepare in the timeout error. */
    @Test
    fun `an interruptible loader that hangs ends in the load timeout error`() {
        val (returned: Boolean, state: PlayerState) = timeoutOutcome(interruptible = true)
        assertTrue(returned, "control: prepare must return by the load timeout")
        assertIs<PlayerState.Error>(state, "$state")
        assertIs<AudioPlayerLoadTimeoutException>(state.cause, "${state.cause}")
    }

    /**
     * `isVlcAudioPlayerAvailable` "Never throws, and remembers a success": sixteen threads ask at once while players
     * whose libVLC refuses its arguments prepare; every answer is the same value, nothing throws, all end in time.
     */
    @Test
    fun `concurrent probes and prepares agree and never throw`() {
        val answers: MutableList<Boolean> = java.util.Collections.synchronizedList(mutableListOf())
        val failures: MutableList<Throwable> = java.util.Collections.synchronizedList(mutableListOf())
        val start = CountDownLatch(1)
        val threads: List<Thread> = (0 until 16).map { index: Int ->
            Thread {
                try {
                    start.await(BOUND_MS, TimeUnit.MILLISECONDS)
                    if (index % 2 == 0) {
                        answers += isVlcAudioPlayerAvailable()
                    } else {
                        val player: AudioPlayer = createVlcjAudioPlayer(vlcArgs = listOf("--kmptoolkit-no-such-libvlc-option"))
                        try {
                            runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.File("/no/such/b2-$index.mp3")) } }
                            assertIs<PlayerState.Error>(player.stateFlow.value)
                        } finally {
                            player.release()
                        }
                    }
                } catch (t: Throwable) {
                    failures += t
                }
            }.also { it.isDaemon = true; it.start() }
        }
        start.countDown()
        threads.forEach { it.join(BOUND_MS) }
        assertTrue(threads.none { it.isAlive }, "a probe or prepare hangs")
        assertEquals(emptyList(), failures.map { it.toString() })
        assertEquals(8, answers.size, "control: every probe answered")
        assertEquals(1, answers.distinct().size, "the probe answered differently to concurrent callers: $answers")
    }


    /**
     * KDoc of `createVlcjAudioPlayer`: `classLoader = null` is "the calling thread's context class loader". The loader is
     * the one of the thread that creates the player, whatever the thread that later calls `prepare` has.
     */
    @Test
    fun `the context class loader of the creating thread resolves assets for a later prepare elsewhere`() {
        val directory: File = AudioClips.privateDirectory()
        try {
            val loader = CountingLoader(buildAssetJar(directory))
            val created: java.util.concurrent.atomic.AtomicReference<AudioPlayer?> = java.util.concurrent.atomic.AtomicReference(null)
            val creator = Thread {
                Thread.currentThread().contextClassLoader = loader
                created.set(
                    createVlcjAudioPlayer(
                        vlcArgs = listOf("--kmptoolkit-no-such-libvlc-option"),
                        assetDirectories = listOf("chaos"),
                    ),
                )
            }
            creator.start()
            creator.join(BOUND_MS)
            val player: AudioPlayer = created.get() ?: error("the creating thread did not finish")
            try {
                // this thread's context class loader does not know the asset
                runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.Asset("a.$extension")) } }
                val state: PlayerState = player.stateFlow.value
                assertIs<PlayerState.Error>(state, "$state")
                assertIs<VlcAudioPlayerException.Unavailable>(state.cause, "the asset was not resolved: ${state.cause}")
                assertTrue(loader.lookups.get() > 0, "control: the creating thread's loader was asked")
            } finally {
                player.release()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private companion object {
        const val STEPS: Int = 40
        const val BOUND_MS: Long = 20_000L
        const val PROMPT_MS: Long = 4_000L
    }
}
