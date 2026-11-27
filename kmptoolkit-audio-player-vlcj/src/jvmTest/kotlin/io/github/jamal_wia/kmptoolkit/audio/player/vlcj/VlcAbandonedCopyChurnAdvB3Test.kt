package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.io.File
import java.io.InputStream
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adversarial round 3, unit B, concurrency-storm, through the public vlcj audio factory (no libVLC needed: the copy of a
 * non-file asset is made before libVLC is looked for). 200 seeded prepare / cancel / unload / superseding-prepare cycles
 * over assets whose stream parks, some ignoring interrupts, gates opened late and out of order.
 *
 * Sentences: PlaybackEngine.load "Work it abandons frees its own resources when it finishes" and the temporary copy
 * "deleted when the media is unloaded" (the copy of a jar asset): when every abandoned read has finished, no temporary
 * copy of this test's assets is left in the temp directory; each reached read finished (control); the player ends Idle.
 */
class VlcAbandonedCopyChurnAdvB3Test {

    private class ChurnLoader : ClassLoader(null) {
        val gates: ConcurrentHashMap<String, CountDownLatch> = ConcurrentHashMap()
        val started: ConcurrentHashMap<String, CountDownLatch> = ConcurrentHashMap()
        val ignoresInterrupt: ConcurrentHashMap<String, Boolean> = ConcurrentHashMap()
        val reads: AtomicInteger = AtomicInteger()
        val ends: AtomicInteger = AtomicInteger()

        fun gate(name: String): CountDownLatch = gates.computeIfAbsent(name) { CountDownLatch(1) }
        fun startedLatch(name: String): CountDownLatch = started.computeIfAbsent(name) { CountDownLatch(1) }

        private val handler: URLStreamHandler = object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection {
                val name: String = url.path.trimStart('/')
                return object : URLConnection(url) {
                    override fun connect() = Unit
                    override fun getInputStream(): InputStream = object : InputStream() {
                        private var counted = false
                        override fun read(): Int {
                            if (!counted) {
                                counted = true
                                reads.incrementAndGet()
                            }
                            startedLatch(name).countDown()
                            try {
                                var tries = 0
                                while (tries++ < 3) {
                                    try {
                                        if (gate(name).await(BOUND_MS, TimeUnit.MILLISECONDS)) break
                                    } catch (e: InterruptedException) {
                                        if (ignoresInterrupt[name] != true) throw java.io.InterruptedIOException("interrupted")
                                    }
                                }
                            } finally {
                                ends.incrementAndGet()
                            }
                            return -1
                        }
                    }
                }
            }
        }

        override fun getResource(name: String): URL? =
            if (name.endsWith(EXTENSION)) URL(null, "kmptb3://assets/$name", handler) else null
    }

    private fun copies(): Set<String> =
        // timing-hygiene-ignore: TH4 private-dir the library makes its copies in the system temp directory; only this test's own extension is listed, nothing is created or deleted here
        File(System.getProperty("java.io.tmpdir")).list { _, name -> name.startsWith("kmptoolkit-video-") && name.endsWith(EXTENSION) }
            ?.toSet() ?: emptySet()

    @Test
    fun `two hundred prepare cancel unload cycles over parked asset streams leave no copy and end idle`() {
        val seed = 2_002L
        val rng = Random(seed)
        val before: Set<String> = copies()
        val loader = ChurnLoader()
        val player: AudioPlayer = createVlcjAudioPlayer(config = AudioPlayerConfig(loadTimeout = Duration.INFINITE), classLoader = loader)
        val pending: MutableList<CountDownLatch> = mutableListOf()
        try {
            runBlocking {
                var previous: Job? = null
                repeat(CYCLES) { cycle: Int ->
                    val name = "track$cycle$EXTENSION"
                    loader.ignoresInterrupt[name] = rng.nextInt(3) == 0
                    val job: Job = launch(Dispatchers.Default) { player.prepare(AudioSource.Asset(name)) }
                    assertTrue(
                        loader.startedLatch(name).await(BOUND_MS, TimeUnit.MILLISECONDS),
                        "seed $seed cycle $cycle: the stream was never read",
                    )
                    pending += loader.gate(name)
                    when (rng.nextInt(3)) {
                        0 -> {
                            job.cancel()
                            assertTrue(withTimeoutOrNull(BOUND_MS) { job.join(); true } ?: false, "seed $seed cycle $cycle: cancel hung")
                        }
                        1 -> {
                            val unloaded: Boolean = withTimeoutOrNull(BOUND_MS) { player.unload(); true } ?: false
                            assertTrue(unloaded, "seed $seed cycle $cycle: unload waited for the stream")
                            assertTrue(withTimeoutOrNull(BOUND_MS) { job.join(); true } ?: false, "seed $seed cycle $cycle: prepare did not return after unload")
                        }
                        else -> previous = job // superseded by the next prepare
                    }
                    if (pending.size > 12) pending.removeAt(0).countDown()
                }
                previous?.cancel()
            }
        } finally {
            loader.gates.values.forEach { it.countDown() }
        }
        runBlocking { withTimeoutOrNull(BOUND_MS) { player.release(); true } }
        var tries = 0
        val settle = CountDownLatch(1)
        while ((loader.ends.get() < loader.reads.get() || copies() != before) && tries++ < SETTLE_TRIES) {
            settle.await(10, TimeUnit.MILLISECONDS)
        }
        assertEquals(CYCLES, loader.reads.get(), "control: every cycle read its stream (seed $seed)")
        assertEquals(loader.reads.get(), loader.ends.get(), "seed $seed: a stream read never ended")
        assertEquals(before, copies(), "seed $seed: temporary copies of abandoned assets were left behind")
        assertEquals(PlayerState.Idle, player.stateFlow.value)
    }

    private companion object {
        const val CYCLES: Int = 200
        const val EXTENSION: String = ".advb3x"
        const val BOUND_MS: Long = 10_000L
        const val SETTLE_TRIES: Int = 1_500
    }
}
