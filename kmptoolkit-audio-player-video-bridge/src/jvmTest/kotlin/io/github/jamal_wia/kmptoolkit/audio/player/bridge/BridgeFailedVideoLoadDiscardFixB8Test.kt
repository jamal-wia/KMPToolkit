@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.FileNotFoundException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * PlaybackEngine.load: "discarding anything loaded before", "must leave nothing playable behind" when it fails,
 * "Cancelled, it leaves nothing loaded", also when the video engine gives up before it drops the source it holds.
 */
class BridgeFailedVideoLoadDiscardFixB8Test {

    private val scripted = ScriptedVideoEngine()

    /** Keeps the source it holds when [beforeReplace] throws, like an engine that resolves before it closes. */
    private var beforeReplace: suspend () -> Unit = {}

    private val video: VideoPlaybackEngine = object : VideoPlaybackEngine by scripted {
        override suspend fun load(source: VideoSource) {
            beforeReplace()
            scripted.load(source)
        }
    }

    private val engine: PlaybackEngine = bridgeOver(video)

    private fun loadFirst() {
        runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.File("/first")) } }
        assertTrue(scripted.holdsSource, "control: the first source is held")
        assertEquals(0, scripted.releaseCount.get(), "a first load adds no release")
    }

    @Test
    fun `a load after a release adds no release of its own`(): Unit = runBlocking {
        loadFirst()
        engine.release()

        withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.File("/second")) }

        assertEquals(1, scripted.releaseCount.get())
        assertTrue(scripted.holdsSource)
    }

    @Test
    fun `a failure of the video load discards the earlier source and stays the failure reported`(): Unit = runBlocking {
        loadFirst()
        beforeReplace = { throw FileNotFoundException("/second") }
        scripted.onRelease = { throw AssertionError("release") }

        val thrown: Throwable? = runCatching { engine.load(AudioSource.File("/second")) }.exceptionOrNull()

        assertIs<FileNotFoundException>(assertIs<Mapped>(thrown).original)
        assertNothingLoaded(engine, scripted)
        assertEquals(1, scripted.releaseCount.get())
    }

    @Test
    fun `a cancelled video load discards the earlier source`(): Unit = runBlocking {
        loadFirst()
        val parked = CompletableDeferred<Unit>()
        beforeReplace = {
            parked.complete(Unit)
            awaitCancellation()
        }
        val load: Job = launch(Dispatchers.Default) { engine.load(AudioSource.File("/second")) }
        withTimeout(HANG_BOUND_MS) { parked.await() }
        assertTrue(scripted.holdsSource, "control: the source is still held while the load is parked")

        withTimeout(HANG_BOUND_MS) { load.cancelAndJoin() }

        assertTrue(load.isCancelled)
        assertNothingLoaded(engine, scripted)
        assertEquals(1, scripted.releaseCount.get())
    }
}
