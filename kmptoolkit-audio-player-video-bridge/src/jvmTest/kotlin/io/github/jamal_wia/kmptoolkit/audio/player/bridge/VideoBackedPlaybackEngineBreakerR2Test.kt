package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Breaker review round 2 of group grp-e (ticket 7.0.0): attacks on the round-1 fixes of `VideoBackedPlaybackEngine`
 * (E-1: the asset lookup made interruptible; E-2: a throwing mapper's fault delivered). Derived from PLAN § 3.2.2
 * and § 3.6 (mapping: "a throwable from load is rethrown as mapFailure(it), except CancellationException").
 *
 * Every wait on another thread has a hard real-time bound ([HANG_BOUND_MS]); a hang is the failure.
 */
class VideoBackedPlaybackEngineBreakerR2Test {

    /**
     * PLAN 3.6: only a `CancellationException` bypasses the mapper. A class loader that fails its own lookup with an
     * `InterruptedException` while nobody cancelled the load is a load failure like any other and must reach the
     * mapper. Red when the bridge's own interruptible wrapper turns that failure into a `CancellationException`
     * (kotlinx `runInterruptible` converts every `InterruptedException`), which then skips the mapper and reaches the
     * player as a cancellation of a load it still wants.
     */
    @Test
    fun `an interrupted lookup that nobody cancelled is a mapped load failure`() = runBlocking {
        val video = ScriptedVideoEngine()
        val own = InterruptedException("lookup interrupted by the loader itself")
        val hostile = object : ClassLoader(null) {
            override fun getResource(name: String): URL? = throw own
        }
        val engine: PlaybackEngine = bridgeOver(video, hostile)

        val thrown: Throwable? = runCatching { engine.load(AudioSource.Asset("x.mp3")) }.exceptionOrNull()

        assertTrue(thrown !is CancellationException, "a non-cancellation failure escaped the mapper as $thrown")
        assertIs<Mapped>(thrown, "the lookup failure was not mapped: $thrown")
        assertIs<InterruptedException>(thrown.original)
        assertTrue(video.loaded.isEmpty())
    }

    /**
     * Cancelling a lookup interrupts an IO worker. The interrupt must not stay on that worker: a later lookup on the
     * same pool that does an interruptible (already open) wait must not fail spuriously. Many cancelled lookups are
     * followed by many normal ones so pool workers are reused.
     */
    @Test
    fun `cancelled lookups leave no interrupt behind on the IO workers`() = runBlocking {
        repeat(CANCELLED_LOOKUPS) { round: Int ->
            val entered = CountDownLatch(1)
            val never = CountDownLatch(1)
            val blocking = object : ClassLoader(null) {
                override fun getResource(name: String): URL? {
                    entered.countDown()
                    never.await()
                    return null
                }
            }
            val engine: PlaybackEngine = bridgeOver(ScriptedVideoEngine(), blocking)
            val job = launch(Dispatchers.Default) { engine.load(AudioSource.Asset("blocked.mp3")) }
            assertTrue(entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "round=$round lookup never started")
            job.cancel()
            val returned: Boolean? = withTimeoutOrNull(HANG_BOUND_MS) {
                job.join()
                true
            }
            never.countDown()
            assertEquals(true, returned, "round=$round a cancelled load did not return")
        }

        val open = CountDownLatch(0)
        val failures: CopyOnWriteArrayList<Throwable> = CopyOnWriteArrayList()
        val video = ScriptedVideoEngine()
        val quiet = object : ClassLoader(null) {
            override fun getResource(name: String): URL? {
                open.await()
                return null
            }
        }
        val engine: PlaybackEngine = bridgeOver(video, quiet, listOf("a", "b"))
        repeat(NORMAL_LOOKUPS) {
            runCatching { engine.load(AudioSource.Asset("tone.mp3")) }.exceptionOrNull()?.let { failures += it }
        }

        assertTrue(failures.isEmpty(), "a lookup failed after cancelled ones: ${failures.firstOrNull()}")
        assertEquals(NORMAL_LOOKUPS, video.loaded.size)
        assertTrue(video.loaded.all { (it as VideoSource.Asset).path == "tone.mp3" })
    }

    /**
     * Cancellation landing on a later candidate (the lookup blocks on the second prefix) returns promptly, never opens
     * a source, and the same engine loads again afterwards.
     */
    @Test
    fun `a load cancelled on a later prefix returns and the engine loads again`() = runBlocking {
        val video = ScriptedVideoEngine()
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val seen: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        val blockingOnSecondPrefix = object : ClassLoader(null) {
            override fun getResource(name: String): URL? {
                seen += name
                if (name == "second/x.mp3" && unblock.count > 0L) {
                    entered.countDown()
                    unblock.await()
                }
                return null
            }
        }
        val engine: PlaybackEngine = bridgeOver(video, blockingOnSecondPrefix, listOf("first", "second"))
        try {
            val job = launch(Dispatchers.Default) { engine.load(AudioSource.Asset("x.mp3")) }
            assertTrue(entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "the second prefix was never tried")
            job.cancel()
            val returned: Boolean? = withTimeoutOrNull(HANG_BOUND_MS) {
                job.join()
                true
            }
            assertEquals(true, returned, "a load cancelled on a later prefix did not return")
            assertTrue(video.loaded.isEmpty(), "a cancelled load opened ${video.loaded}")
        } finally {
            unblock.countDown()
        }

        engine.load(AudioSource.Asset("x.mp3"))

        assertEquals(listOf("x.mp3"), video.loaded.map { (it as VideoSource.Asset).path })
        assertEquals(listOf("x.mp3", "first/x.mp3", "second/x.mp3"), seen.takeLast(3))
    }

    /** E-2 fix: a mapper that throws a `CancellationException` from the listener path delivers it and never throws it
     *  onto the reporting (foreign) thread. */
    @Test
    fun `a mapper throwing a cancellation from the listener path delivers it and never throws on the reporter`() {
        val video = ScriptedVideoEngine()
        val fault = CancellationException("mapper fault")
        val engine: PlaybackEngine = bridgeOver(video, mapFailure = { throw fault })
        val listener = RecordingListener()
        engine.setListener(listener)
        var reporterError: Throwable? = null
        val reporter = Thread {
            try {
                video.current!!.onFailed(IllegalStateException("raw"))
            } catch (failure: Throwable) {
                reporterError = failure
            }
        }.also { it.start() }
        reporter.join(HANG_BOUND_MS)

        assertTrue(!reporter.isAlive, "hang")
        assertEquals(null, reporterError)
        assertEquals(listOf<Throwable>(fault), listener.failures.toList())
    }

    private companion object {
        const val CANCELLED_LOOKUPS: Int = 32
        const val NORMAL_LOOKUPS: Int = 256
    }
}
