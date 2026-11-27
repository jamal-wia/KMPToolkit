@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The bridge: "A load that fails or is cancelled before it reaches the video engine (a refused blank path, a failed or
 * cancelled asset lookup) releases the video engine first, so the source loaded before does not survive it." What that
 * release throws, an `Error` included, never replaces how the load itself ended (PlaybackEngine: "load reports failure
 * by throwing", "Cancelled, it leaves nothing loaded").
 */
class BridgePreVideoDiscardAdvB8Test {

    private val gate = CountDownLatch(1)
    private val parked = MutableStateFlow(0)
    private val asked = MutableStateFlow<List<String>>(emptyList())
    private val refusal = IllegalStateException("the loader refuses")

    private val loader: ClassLoader = object : ClassLoader(null) {
        override fun getResource(name: String): URL? {
            asked.update { it + name }
            if (name == "refused.mp3") throw refusal
            if (name.startsWith("park")) {
                parked.update { it + 1 }
                while (true) {
                    try {
                        check(gate.await(BOUND_MS * 6, TimeUnit.MILLISECONDS)) { "the test never opened the gate" }
                        return null
                    } catch (ignored: InterruptedException) {
                        // A loader that ignores interrupts.
                    }
                }
            }
            return null
        }
    }

    private fun bridge(video: ScriptedVideoEngine): PlaybackEngine =
        videoBackedPlaybackEngine(video, loader, emptyList(), 0f..8f) { it }

    private fun loadedWithThrowingRelease(error: Error): Pair<ScriptedVideoEngine, PlaybackEngine> = runBlocking {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridge(video)
        engine.load(AudioSource.File("/first"))
        assertTrue(video.holdsSource, "control: the first source is held")
        video.onRelease = { throw error }
        video to engine
    }

    @Test
    fun `an Error from the release does not replace the refusal of a blank path`(): Unit = runBlocking {
        val (video, engine) = loadedWithThrowingRelease(AssertionError("release"))

        val thrown: Throwable? = runCatching { engine.load(AudioSource.Asset("/ ")) }.exceptionOrNull()

        assertIs<IllegalArgumentException>(thrown)
        assertEquals(1, video.releaseCount.get(), "control: the throwing release ran")
        assertFalse(video.holdsSource)
    }

    @Test
    fun `an Error from the release does not replace the failure of the lookup`(): Unit = runBlocking {
        val (video, engine) = loadedWithThrowingRelease(AssertionError("release"))

        val thrown: Throwable? = runCatching { engine.load(AudioSource.Asset("refused.mp3")) }.exceptionOrNull()

        assertIs<IllegalStateException>(thrown)
        assertEquals(refusal.message, thrown.message)
        assertEquals(1, video.releaseCount.get(), "control: the throwing release ran")
        assertEquals(1, video.loaded.size, "the failed lookup never reached the video engine")
    }

    @Test
    fun `an Error from the release does not replace the cancellation of a parked lookup`(): Unit = runBlocking {
        val error = AssertionError("release")
        val (video, engine) = loadedWithThrowingRelease(error)
        val scope = CoroutineScope(Dispatchers.Default)
        val ended = MutableStateFlow<Throwable?>(null)
        try {
            val load: Job = scope.launch {
                try {
                    engine.load(AudioSource.Asset("park.mp3"))
                } catch (failure: Throwable) {
                    ended.value = failure
                    throw failure
                }
            }
            withTimeout(BOUND_MS) { parked.first { it == 1 } }

            withTimeout(BOUND_MS) { load.cancelAndJoin() }

            val thrown: Throwable = assertNotNull(ended.value)
            assertIs<kotlin.coroutines.cancellation.CancellationException>(thrown)
            assertEquals(1, video.releaseCount.get(), "control: the throwing release ran")
        } finally {
            gate.countDown()
            scope.cancel()
        }
    }

    @Test
    fun `a load cancelled while queued behind a full process pool still discards the earlier source`(): Unit = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val video = ScriptedVideoEngine()
            val engine: PlaybackEngine = bridge(video)
            engine.load(AudioSource.File("/first"))
            // Four engines, each at its share, exhaust the process bound.
            val engines: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_PROCESS / VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE
            repeat(engines) { index: Int ->
                val other: PlaybackEngine = bridge(ScriptedVideoEngine())
                repeat(VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE) { slot: Int ->
                    scope.launch { other.load(AudioSource.Asset("park-$index-$slot.mp3")) }
                }
            }
            withTimeout(BOUND_MS) { parked.first { it == VideoBackedPlaybackEngine.LOOKUPS_PER_PROCESS } }
            // Undispatched: load is entered, up to its wait for a lookup permit, before the cancel below.
            val queued: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                engine.load(AudioSource.Asset("queued.mp3"))
            }
            // A File load needs no lookup, so a full pool never holds it: control that the pool does not block everything.
            withTimeout(BOUND_MS) { bridge(ScriptedVideoEngine()).load(AudioSource.File("/other")) }
            assertTrue(video.holdsSource, "control: the earlier source is still held while the next load is queued")
            assertFalse(queued.isCompleted, "control: the load is queued")

            withTimeout(BOUND_MS) { queued.cancelAndJoin() }

            assertFalse(video.holdsSource, "a cancelled queued load left the earlier source loaded")
            assertFalse("queued.mp3" in asked.value, "a cancelled queued lookup was started")
            assertSame(null, video.current)
        } finally {
            gate.countDown()
            scope.cancel()
            // Every permit is back before the next test class: a fresh engine's lookup completes.
            withTimeout(BOUND_MS) { runCatching { bridge(ScriptedVideoEngine()).load(AudioSource.Asset("after.mp3")) } }
        }
    }

    private companion object {
        const val BOUND_MS: Long = 10_000L
    }
}
