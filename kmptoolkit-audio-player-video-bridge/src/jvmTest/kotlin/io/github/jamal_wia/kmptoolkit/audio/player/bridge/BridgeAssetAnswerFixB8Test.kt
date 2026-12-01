@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.net.URI
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The hook of `videoBackedPlaybackEngine`: "called once for every asset load whose lookup ended, on the loading
 * coroutine, before the video engine's load: name is the path the video engine is given, url is what classLoader
 * answered for exactly that name (null when no candidate exists). Never called for a refused, failed or cancelled
 * lookup, nor for a file or remote source. What it throws fails the load like a failed lookup."
 */
class BridgeAssetAnswerFixB8Test {

    private val found = URI("file:/nowhere/found.mp3").toURL()

    private val loader: ClassLoader = object : ClassLoader(null) {
        override fun getResource(name: String): URL? {
            if (name == "refused.mp3") throw IllegalStateException("the loader refuses")
            return if (name == "sounds/clip.mp3" || name == "plain.mp3") found else null
        }
    }

    private val video = ScriptedVideoEngine()
    private val log = MutableStateFlow<List<String>>(emptyList())

    private fun bridge(hook: (String, URL?) -> Unit = { name: String, url: URL? -> record(name, url) }): PlaybackEngine =
        videoBackedPlaybackEngine(video, loader, listOf("sounds"), 0f..8f, hook) { it }

    private fun record(name: String, url: URL?) {
        log.update { it + "$name=$url after ${video.loaded.size} video loads" }
    }

    private fun load(engine: PlaybackEngine, source: AudioSource): Throwable? =
        runBlocking { withTimeout(HANG_BOUND_MS) { runCatching { engine.load(source) }.exceptionOrNull() } }

    @Test
    fun `the hook gets the name and the url the lookup was answered before the video load`() {
        val engine: PlaybackEngine = bridge()

        load(engine, AudioSource.Asset("/clip.mp3"))
        load(engine, AudioSource.Asset("plain.mp3"))
        load(engine, AudioSource.Asset("//missing.mp3"))

        assertEquals(
            listOf(
                "sounds/clip.mp3=$found after 0 video loads",
                "plain.mp3=$found after 1 video loads",
                "missing.mp3=null after 2 video loads",
            ),
            log.value,
        )
        assertEquals(3, video.loaded.size, "control: every load reached the video engine")
    }

    @Test
    fun `a refused or failed lookup and a file or remote source never reach the hook`() {
        val engine: PlaybackEngine = bridge()

        assertIs<IllegalArgumentException>(load(engine, AudioSource.Asset("/ ")))
        assertIs<IllegalStateException>(load(engine, AudioSource.Asset("refused.mp3")))
        load(engine, AudioSource.File("/clip.mp3"))
        load(engine, AudioSource.Remote("https://example.test/clip.mp3"))

        assertEquals(emptyList(), log.value)
        assertEquals(2, video.loaded.size, "control: the file and the remote source were loaded")
    }

    @Test
    fun `a hook that throws fails the load without reaching the video engine`() {
        val engine: PlaybackEngine = bridge { _: String, _: URL? -> throw IllegalStateException("hook") }

        assertIs<IllegalStateException>(load(engine, AudioSource.Asset("plain.mp3")))

        assertEquals(0, video.loaded.size)
        assertEquals(1, video.releaseCount.get(), "the earlier source is discarded")
    }
}
