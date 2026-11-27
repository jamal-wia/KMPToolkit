package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.testsupport.stateCell
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Calls back into the player from inside the parts of a `load` the bridge adds: the class loader on the lookup thread,
 * the release the bridge makes to discard the earlier source after a failed lookup, and the video engine's own load.
 * AudioPlayer: after release the state is Idle; PlaybackEngine.dispose: "Called exactly once ... after the last
 * release; nothing is called afterwards"; PlaybackEngine.load: "discarding anything loaded before".
 */
class BridgeCallsFromInsideLoadAdvB9Test {

    private val scripted = ScriptedVideoEngine()

    /** Run once, by the first release after the class loader was asked for [BROKEN]: the bridge's own discard. */
    private var inDiscard: (() -> Unit)? by stateCell(null)
    private var discardArmed: Boolean by stateCell(false)
    private var inVideoLoad: (() -> Unit)? by stateCell(null)
    private var inLoader: (() -> Unit)? by stateCell(null)

    private val video: VideoPlaybackEngine = object : VideoPlaybackEngine by scripted {
        override suspend fun load(source: VideoSource) {
            scripted.load(source)
            inVideoLoad?.also { inVideoLoad = null }?.invoke()
        }

        override fun release() {
            scripted.release()
            if (discardArmed) {
                discardArmed = false
                inDiscard?.invoke()
            }
        }
    }

    private val loader: ClassLoader = object : ClassLoader(null) {
        override fun getResource(name: String): URL? {
            if (name == BROKEN) {
                discardArmed = true
                throw IllegalStateException("broken loader")
            }
            inLoader?.also { inLoader = null }?.invoke()
            return null
        }
    }

    private val player: AudioPlayer = createAudioPlayer(
        engine = bridgeOver(video, classLoader = loader),
        config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
        coroutineContext = Dispatchers.Unconfined,
    )

    private fun prepare(source: AudioSource): Unit = runBlocking {
        withTimeout(HANG_BOUND_MS) { launch(Dispatchers.Default) { player.prepare(source) }.join() }
    }

    private fun loadFirst() {
        prepare(AudioSource.File("/first"))
        assertIs<PlayerState.Ready>(player.stateFlow.value)
    }

    private fun assertDisposedLast() {
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(1, scripted.disposeCount.get())
        assertEquals("dispose", scripted.calls.last())
        assertTrue(!scripted.holdsSource, "a source is still held")
    }

    @Test
    fun `a release from inside the discard of a failed lookup disposes once and last`() {
        loadFirst()
        var ran = false
        inDiscard = {
            ran = true
            player.release()
        }

        prepare(AudioSource.Asset(BROKEN))

        assertTrue(ran, "control: the discard ran the call")
        assertDisposedLast()
    }

    @Test
    fun `an unload from inside the discard of a failed lookup leaves the player idle`() {
        loadFirst()
        var ran = false
        inDiscard = {
            ran = true
            player.unload()
        }

        prepare(AudioSource.Asset(BROKEN))

        assertTrue(ran, "control: the discard ran the call")
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertTrue(!scripted.holdsSource)
        assertEquals(0, scripted.disposeCount.get())
        loadFirst()
        player.release()
        assertDisposedLast()
    }

    @Test
    fun `a prepare started from inside the discard of a failed lookup wins`() {
        loadFirst()
        var nested: Job? = null
        runBlocking {
            inDiscard = {
                nested = launch(Dispatchers.Unconfined) { player.prepare(AudioSource.File("/nested")) }
            }
            withTimeout(HANG_BOUND_MS) {
                launch(Dispatchers.Default) { player.prepare(AudioSource.Asset(BROKEN)) }.join()
                checkNotNull(nested) { "control: the discard started the nested prepare" }.join()
            }
        }

        assertIs<PlayerState.Ready>(player.stateFlow.value)
        assertEquals<VideoSource>(VideoSource.File("/nested"), scripted.loaded.last())
        assertTrue(scripted.holdsSource)
        player.release()
        assertDisposedLast()
    }

    @Test
    fun `a release from inside the video engine load disposes once after the load returned`() {
        var ran = false
        inVideoLoad = {
            ran = true
            player.release()
            assertEquals(0, scripted.disposeCount.get(), "dispose overlapped the load")
        }

        prepare(AudioSource.File("/first"))

        assertTrue(ran, "control: the load ran the call")
        assertDisposedLast()
    }

    @Test
    fun `a release from inside the class loader keeps the asset away from the video engine`() {
        var ran = false
        inLoader = {
            ran = true
            player.release()
        }

        prepare(AudioSource.Asset("clip.mp3"))
        // The lookup thread may still be on its way out; the player's calls are over once dispose has arrived.
        runBlocking {
            withTimeout(HANG_BOUND_MS) { while (scripted.disposeCount.get() == 0) yield() }
        }

        assertTrue(ran, "control: the loader ran the call")
        assertEquals(emptyList<VideoSource>(), scripted.loaded.toList())
        assertDisposedLast()
    }

    private companion object {
        const val BROKEN: String = "broken.mp3"
    }
}
