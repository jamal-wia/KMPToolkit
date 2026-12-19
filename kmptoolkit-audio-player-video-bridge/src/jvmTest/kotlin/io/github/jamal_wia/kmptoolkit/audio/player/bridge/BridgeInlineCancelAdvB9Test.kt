package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.net.URL
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The real player over the bridge with callers on `Dispatchers.Unconfined`, so that cancelling a parked asset lookup
 * resumes the cancelled load inline, on the cancelling thread, and with a class loader that calls the player back from
 * the lookup thread. PlaybackEngine: "Any method may be called from any thread ..., never two at once", dispose
 * "Called exactly once, from AudioPlayer.release(), after the last release ...; nothing is called afterwards",
 * "Cancelled, it leaves nothing loaded".
 */
class BridgeInlineCancelAdvB9Test {

    /** Counts calls that arrive while another call, `load` included, is still running. */
    private class Exclusive(private val target: PlaybackEngine) : PlaybackEngine by target {
        val inside: AtomicInteger = AtomicInteger()
        val overlaps: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        val afterDispose: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        val disposals: AtomicInteger = AtomicInteger()

        private fun enter(name: String) {
            if (disposals.get() > 0) afterDispose += name
            if (inside.getAndIncrement() != 0) overlaps += name
        }

        private fun <T> call(name: String, block: () -> T): T {
            enter(name)
            try {
                return block()
            } finally {
                inside.decrementAndGet()
            }
        }

        override suspend fun load(source: AudioSource) {
            enter("load")
            try {
                target.load(source)
            } finally {
                inside.decrementAndGet()
            }
        }

        override fun setListener(listener: PlaybackEngineListener?): Unit =
            call("setListener") { target.setListener(listener) }

        override fun release(): Unit = call("release") { target.release() }

        override fun dispose() {
            call("dispose") { target.dispose() }
            disposals.incrementAndGet()
        }

        override fun setSpeed(speed: Float): Unit = call("setSpeed") { target.setSpeed(speed) }

        override fun setVolume(volume: Float): Unit = call("setVolume") { target.setVolume(volume) }

        override fun setLooping(looping: Boolean): Unit = call("setLooping") { target.setLooping(looping) }

        override fun durationMs(): Long = call("durationMs") { target.durationMs() }

        override fun positionMs(): Long = call("positionMs") { target.positionMs() }
    }

    private class Park(val inLoader: (() -> Unit)?) {
        val entered: CountDownLatch = CountDownLatch(1)
        val gate: CountDownLatch = CountDownLatch(1)
    }

    private class ParkingLoader(val parks: ConcurrentHashMap<String, Park>) : ClassLoader(null) {
        override fun getResource(name: String): URL? {
            val park: Park = parks[name] ?: return null
            park.inLoader?.invoke()
            park.entered.countDown()
            var tries = 0
            while (tries++ < 3) {
                try {
                    if (park.gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) break
                } catch (_: InterruptedException) {
                    // ignores interrupts on purpose
                }
            }
            return null
        }
    }

    @Test
    fun `seeded inline cancellations never overlap engine calls and leave only the last prepared source`() {
        var inlineFromLoader = 0
        var superseded = 0
        for (seed in 1..SEEDS) {
            val video = ScriptedVideoEngine()
            val parks = ConcurrentHashMap<String, Park>()
            val engine = Exclusive(bridgeOver(video, classLoader = ParkingLoader(parks)))
            val player: AudioPlayer = createAudioPlayer(
                engine = engine,
                config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
                coroutineContext = Dispatchers.Unconfined,
            )
            val random = Random(seed.toLong())
            val history = StringBuilder("seed $seed:")
            runBlocking {
                val jobs = mutableListOf<Job>()
                var parkedName: String? = null
                var expected: String? = null
                for (step in 0 until STEPS) {
                    val op: Int = random.nextInt(6)
                    val name = "n$step"
                    history.append(' ').append(op)
                    when (op) {
                        0 -> {
                            if (parkedName != null) superseded++
                            val job: Job = launch(Dispatchers.Unconfined) { player.prepare(AudioSource.Asset(name)) }
                            jobs += job
                            withTimeout(HANG_BOUND_MS) { job.join() }
                            parkedName = null
                            expected = name
                        }
                        1 -> {
                            if (parkedName != null) superseded++
                            val park = Park(inLoader = null)
                            parks[name] = park
                            jobs += launch(Dispatchers.Unconfined) { player.prepare(AudioSource.Asset(name)) }
                            assertTrue(park.entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "$history: not parked")
                            parkedName = name
                            expected = null
                        }
                        2 -> parkedName?.let { waiting: String ->
                            val job: Job = jobs.last()
                            parks.getValue(waiting).gate.countDown()
                            withTimeout(HANG_BOUND_MS) { job.join() }
                            parkedName = null
                            expected = waiting
                        }
                        3 -> {
                            player.unload()
                            parkedName = null
                            expected = null
                        }
                        4 -> parkedName?.let { waiting: String ->
                            val job: Job = jobs.last()
                            job.cancel()
                            withTimeout(HANG_BOUND_MS) { job.join() }
                            parkedName = null
                            expected = null
                        }
                        else -> {
                            if (parkedName != null) superseded++
                            // The loader unloads the player from the lookup thread, in the middle of its own lookup.
                            val returned = CountDownLatch(1)
                            val park = Park(inLoader = {
                                player.unload()
                                returned.countDown()
                            })
                            parks[name] = park
                            val job: Job = launch(Dispatchers.Unconfined) { player.prepare(AudioSource.Asset(name)) }
                            jobs += job
                            assertTrue(returned.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "$history: unload hung")
                            withTimeout(HANG_BOUND_MS) { job.join() }
                            park.gate.countDown()
                            inlineFromLoader++
                            parkedName = null
                            expected = null
                        }
                    }
                    val state: PlayerState = player.stateFlow.value
                    val wanted: String? = expected
                    if (wanted != null) {
                        assertTrue(state is PlayerState.Ready, "$history: $state")
                        assertEquals(VideoSource.Asset(wanted), video.loaded.last(), history.toString())
                        assertTrue(video.holdsSource, history.toString())
                    } else {
                        assertTrue(state is PlayerState.Idle || state is PlayerState.Preparing, "$history: $state")
                        assertTrue(!video.holdsSource, "$history: still held")
                    }
                }
                player.release()
                parks.values.forEach { park: Park -> park.gate.countDown() }
                withTimeout(HANG_BOUND_MS) { jobs.forEach { job: Job -> job.join() } }
            }
            assertEquals(emptyList(), engine.overlaps.toList(), history.toString())
            assertEquals(emptyList(), engine.afterDispose.toList(), history.toString())
            assertEquals(1, engine.disposals.get(), history.toString())
            assertEquals(1, video.disposeCount.get(), history.toString())
            assertTrue(!video.holdsSource, "$history: held after release")
        }
        assertTrue(inlineFromLoader > 0, "control: the loader called the player")
        assertTrue(superseded > 0, "control: some parked loads were replaced")
    }

    @Test
    fun `a cancel before or after the lookup opens never reaches the video engine late and gives every place back`() {
        val video = ScriptedVideoEngine()
        val parks = ConcurrentHashMap<String, Park>()
        val engine: PlaybackEngine = bridgeOver(video, classLoader = ParkingLoader(parks))
        var cancelled = 0
        var completed = 0
        runBlocking {
            for (round in 0 until RACES) {
                val name = "r$round"
                val park = Park(inLoader = null)
                parks[name] = park
                val job: Job = launch(Dispatchers.Default) { engine.load(AudioSource.Asset(name)) }
                assertTrue(park.entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "round $round")
                val openFirst: Boolean = round == 0
                if (openFirst) park.gate.countDown()
                // Round 0 lets the load run to its end; round 1 cancels it while the lookup is still parked.
                if (openFirst) withTimeout(HANG_BOUND_MS) { job.join() }
                job.cancel()
                if (!openFirst) park.gate.countDown()
                withTimeout(HANG_BOUND_MS) { job.join() }
                val reached: Boolean = video.loaded.lastOrNull() == VideoSource.Asset(name)
                // A load that reached the video engine ran to its end; one that did not leaves nothing loaded.
                if (reached) {
                    completed++
                    engine.release()
                } else {
                    cancelled++
                    assertTrue(!video.holdsSource, "round $round: still held")
                }
            }
            val seen: Int = video.loaded.size
            // All the places of the engine are free again: this many lookups can be parked at the same time.
            val parked: List<Pair<Park, Job>> = List(VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE) { index: Int ->
                val name = "last$index"
                val park = Park(inLoader = null)
                parks[name] = park
                park to launch(Dispatchers.Default) { engine.load(AudioSource.Asset(name)) }
            }
            try {
                parked.forEach { (park: Park, _: Job) ->
                    assertTrue(park.entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "a place was not given back")
                }
                assertEquals(seen, video.loaded.size, "a lookup of an earlier round reached the video engine late")
            } finally {
                parked.forEach { (_: Park, job: Job) -> job.cancel() }
                parked.forEach { (park: Park, _: Job) -> park.gate.countDown() }
            }
        }
        assertEquals(RACES, cancelled + completed)
        assertTrue(cancelled > 0, "control: the parked load was cancelled")
        assertTrue(completed > 0, "control: the opened load ran to its end")
    }

    private companion object {
        const val SEEDS: Int = 150
        const val STEPS: Int = 14
        const val RACES: Int = 2
    }
}
