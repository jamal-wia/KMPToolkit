package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 6, unit B, character translation-equivalence + lifecycle-chaos: release, dispose and listener swaps
 * from inside every callback, a video engine that re-enters the bridge from inside its own `setListener`, a class
 * loader that calls the engine from its lookup thread, and many release/reload cycles on one engine.
 *
 * Contract sentences: PlaybackEngine "The listener may be called from any thread, including from inside one of these
 * calls"; "Never call the listener after release returns"; setListener "replacing any previous one. Passing null
 * detaches"; bridge docs/01-overview.md `setListener` row: "a callback that arrives late from a detached or replaced
 * listener is dropped" and "the engine ends up with the listener of the call that started last"; `dispose`:
 * "Forwarded to the video engine exactly once"; PlaybackEngine "`load` after `release` must work".
 */
class BridgeLifecycleAdvB6Test {

    /** A listener that runs [onFirst] inside its first event and records every event it hears. */
    private class ActingListener(val onFirst: () -> Unit) : PlaybackEngineListener {
        val events: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        override fun onCompleted() = record("completed")
        override fun onFailed(cause: Throwable) = record("failed")
        override fun onBufferingChanged(isBuffering: Boolean) = record("buffering=$isBuffering")
        private fun record(name: String) {
            events += name
            if (events.size == 1) onFirst()
        }
    }

    /**
     * A video engine that reports a burst of three events from inside `start()`. [queued]: all three go to the listener
     * that was installed when the burst began (callbacks already queued on a platform thread); otherwise each goes to
     * whoever is installed at that moment.
     */
    private class BurstingVideo(val inner: ScriptedVideoEngine, val queued: Boolean) : VideoPlaybackEngine by inner {
        override fun start() {
            inner.start()
            val first: VideoPlaybackEngineListener? = inner.current
            fun target(): VideoPlaybackEngineListener? = if (queued) first else inner.current
            target()?.onCompleted()
            target()?.onBufferingChanged(true)
            target()?.onFailed(IllegalStateException("burst"))
        }
    }

    private fun burstOutcome(
        queued: Boolean = true,
        act: (PlaybackEngine, ScriptedVideoEngine) -> Unit,
    ): Triple<List<String>, ScriptedVideoEngine, PlaybackEngine> {
        val scripted = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(BurstingVideo(scripted, queued))
        val listener = ActingListener { act(engine, scripted) }
        engine.setListener(listener)
        engine.start()
        return Triple(listener.events.toList(), scripted, engine)
    }

    @Test
    fun `control - a listener that does nothing hears the whole burst`() {
        val (events: List<String>, _, _) = burstOutcome { _, _ -> }
        assertEquals(listOf("completed", "buffering=true", "failed"), events)
    }

    @Test
    fun `a listener that detaches itself inside its first event hears nothing more of the burst`() {
        val (events: List<String>, _, _) = burstOutcome { engine: PlaybackEngine, _ -> engine.setListener(null) }
        assertEquals(listOf("completed"), events, "events after setListener(null) returned")
    }

    @Test
    fun `a listener that releases the engine inside its first event hears nothing more and the engine stays reusable`() {
        val (events: List<String>, scripted: ScriptedVideoEngine, engine: PlaybackEngine) =
            burstOutcome { engine: PlaybackEngine, _ -> engine.setListener(null); engine.release() }
        assertEquals(listOf("completed"), events)
        assertEquals(1, scripted.releaseCount.get())
        // load after release must work, on the same engine
        runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.Remote("https://example.test/again.mp3")) } }
        assertEquals(1, scripted.loaded.size)
    }

    @Test
    fun `a listener that disposes the engine inside its first event leaves one dispose and a second one is a no-op`() {
        val (events: List<String>, scripted: ScriptedVideoEngine, engine: PlaybackEngine) =
            burstOutcome { engine: PlaybackEngine, _ -> engine.setListener(null); engine.release(); engine.dispose() }
        engine.dispose()
        assertEquals(listOf("completed"), events)
        assertEquals(1, scripted.disposeCount.get(), "dispose forwarded more than once")
        assertEquals("dispose", scripted.calls.last())
    }

    @Test
    fun `a listener that replaces itself inside its first event passes the rest of the burst to the replacement only`() {
        val second = ActingListener { }
        val (events: List<String>, _, _) =
            burstOutcome(queued = false) { engine: PlaybackEngine, _ -> engine.setListener(second) }
        assertEquals(listOf("completed"), events, "the replaced listener heard more after it was replaced")
        assertEquals(listOf("buffering=true", "failed"), second.events.toList())
    }

    @Test
    fun `callbacks already queued for a replaced listener reach neither listener`() {
        val second = ActingListener { }
        val (events: List<String>, _, _) = burstOutcome { engine: PlaybackEngine, _ -> engine.setListener(second) }
        assertEquals(listOf("completed"), events, "the replaced listener heard more after it was replaced")
        assertEquals(emptyList(), second.events.toList(), "a queued callback of the old forwarder reached the new listener")
    }

    /** A video engine whose `setListener` re-enters the bridge, storing the listener before or after the re-entry. */
    private class ReenteringVideo(val inner: ScriptedVideoEngine, val storeFirst: Boolean) : VideoPlaybackEngine by inner {
        var reenter: (() -> Unit)? = null
        override fun setListener(listener: VideoPlaybackEngineListener?) {
            val action: (() -> Unit)? = reenter
            reenter = null
            if (storeFirst) inner.setListener(listener)
            action?.invoke()
            if (!storeFirst) inner.setListener(listener)
        }
    }

    private fun reentrantInstall(storeFirst: Boolean) {
        val scripted = ScriptedVideoEngine()
        val video = ReenteringVideo(scripted, storeFirst)
        val engine: PlaybackEngine = bridgeOver(video)
        val a = ActingListener { }
        val b = ActingListener { }
        video.reenter = { engine.setListener(b) }

        engine.setListener(a)

        // The video engine must end up holding what the bridge says is current: the listener installed by the
        // re-entrant (later) call. An event reported now reaches B once and A never.
        val installed: VideoPlaybackEngineListener? = scripted.current
        assertTrue(installed != null, "the video engine holds no listener after overlapping installs")
        installed.onCompleted()
        assertEquals(listOf("completed"), b.events.toList(), "storeFirst=$storeFirst: the later listener did not hear it")
        assertEquals(emptyList(), a.events.toList(), "storeFirst=$storeFirst: the replaced listener heard it")
    }

    @Test
    fun `a video engine that re-enters setListener from inside its own setListener ends holding the later listener - store after`() =
        reentrantInstall(storeFirst = false)

    @Test
    fun `a video engine that re-enters setListener from inside its own setListener ends holding the later listener - store before`() =
        reentrantInstall(storeFirst = true)

    @Test
    fun `fifty release and reload cycles on one engine deliver every completion once and dispose once at the end`() {
        val scripted = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(scripted)
        val listener = ActingListener { }
        engine.setListener(listener)
        runBlocking {
            withTimeout(HANG_BOUND_MS) {
                repeat(CYCLES) { index: Int ->
                    engine.load(AudioSource.Remote("https://example.test/$index.mp3"))
                    scripted.current?.onCompleted()
                    engine.release()
                }
            }
        }
        assertEquals(CYCLES, listener.events.size)
        assertEquals(CYCLES, scripted.releaseCount.get(), "control: every cycle released")
        assertEquals(CYCLES, scripted.loaded.size)
        assertEquals(0, scripted.disposeCount.get())
        engine.dispose()
        assertEquals(1, scripted.disposeCount.get())
    }

    @Test
    fun `a class loader that calls the engine from its lookup thread does not deadlock the load`() {
        val scripted = ScriptedVideoEngine()
        val seen = CopyOnWriteArrayList<String>()
        lateinit var engine: PlaybackEngine
        val loader = object : ClassLoader(null) {
            override fun getResource(name: String): URL? {
                engine.setListener(ActingListener { })
                engine.setListener(null)
                engine.pause()
                seen += "durationMs=${engine.durationMs()}"
                engine.release()
                return null
            }
        }
        engine = bridgeOver(scripted, loader)
        runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.Asset("x.mp3")) } }
        assertEquals(listOf("durationMs=0"), seen.toList().map { value: String -> value }, "control: the loader ran")
        assertEquals(1, scripted.loaded.size)
        assertEquals(1, scripted.releaseCount.get())
    }

    private companion object {
        const val CYCLES: Int = 50
    }
}
