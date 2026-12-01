package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import java.io.File
import java.net.URL
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Asset-path resolution of the bridge (PLAN 3.6, 6.3): directory resource, jar entry, odd names, prefixes, miss. */
class VideoBackedAssetResolutionTest {

    private val dirs: MutableList<File> = mutableListOf()

    @AfterTest
    fun cleanUp() {
        dirs.forEach { dir: File -> dir.deleteRecursively() }
    }

    private fun newDir(): File = privateDir().also { dir: File -> dirs += dir }

    private fun opened(
        loader: ClassLoader,
        assetPath: String,
        directories: List<String> = emptyList(),
    ): String = runBlocking {
        val video = FakeVideoPlaybackEngine()
        bridgeOver(video, loader, directories).load(AudioSource.Asset(assetPath))
        (video.loadedSources.single() as VideoSource.Asset).path
    }

    @Test
    fun `a resource in a directory class path is found as given`() {
        val root: File = newDir().also { it.writeResource("sounds/ding.mp3") }

        assertEquals("sounds/ding.mp3", opened(isolatedLoader(root), "sounds/ding.mp3"))
    }

    @Test
    fun `an entry of a jar is found as given`() {
        val jar = File(newDir(), "assets.jar")
        buildJar(jar, listOf("audio/voice.m4a"))

        assertEquals("audio/voice.m4a", opened(jarLoader(jar), "audio/voice.m4a"))
    }

    @Test
    fun `a leading slash is stripped, found or not`() {
        val root: File = newDir().also { it.writeResource("a.mp3") }
        val loader = isolatedLoader(root)

        assertEquals("a.mp3", opened(loader, "/a.mp3"))
        assertEquals("a.mp3", opened(loader, "///a.mp3"))
        assertEquals("missing.mp3", opened(loader, "/missing.mp3"))
    }

    @Test
    fun `spaces in a name survive in a directory and in a jar`() {
        val root: File = newDir().also { it.writeResource("my sounds/the ding.mp3") }
        val jar = File(newDir(), "s.jar")
        buildJar(jar, listOf("my sounds/the ding.mp3"))

        assertEquals("my sounds/the ding.mp3", opened(isolatedLoader(root), "my sounds/the ding.mp3", listOf("pre")))
        assertEquals("my sounds/the ding.mp3", opened(jarLoader(jar), "my sounds/the ding.mp3", listOf("pre")))
    }

    @Test
    fun `a prefix is applied to a name with spaces`() {
        val root: File = newDir().also { it.writeResource("assets/my sounds/the ding.mp3") }

        assertEquals(
            "assets/my sounds/the ding.mp3",
            opened(isolatedLoader(root), "my sounds/the ding.mp3", listOf("assets")),
        )
    }

    @Test
    fun `non BMP names in a directory and in a jar are resolved`() {
        val name = "sounds/🎵 song 😀.mp3"
        val root: File = newDir().also { it.writeResource(name) }
        val jar = File(newDir(), "emoji.jar")
        buildJar(jar, listOf(name))

        assertEquals(name, opened(isolatedLoader(root), name, listOf("zzz")))
        assertEquals(name, opened(jarLoader(jar), name, listOf("zzz")))
        assertEquals(name, opened(jarLoader(jar), "/$name"))
    }

    @Test
    fun `the as given path wins over every prefix`() {
        val root: File = newDir().also {
            it.writeResource("x.mp3")
            it.writeResource("first/x.mp3")
        }

        assertEquals("x.mp3", opened(isolatedLoader(root), "x.mp3", listOf("first")))
    }

    @Test
    fun `prefixes are tried in list order`() {
        val root: File = newDir().also {
            it.writeResource("second/x.mp3")
            it.writeResource("third/x.mp3")
        }
        val loader = isolatedLoader(root)

        assertEquals("second/x.mp3", opened(loader, "x.mp3", listOf("first", "second", "third")))
        assertEquals("third/x.mp3", opened(loader, "x.mp3", listOf("third", "second")))
    }

    @Test
    fun `a trailing slash on a prefix is trimmed and a blank prefix is ignored`() {
        val root: File = newDir().also { it.writeResource("dir/x.mp3") }
        val loader = isolatedLoader(root)

        assertEquals("dir/x.mp3", opened(loader, "x.mp3", listOf("", "/", "dir/")))
        assertEquals("dir/x.mp3", opened(loader, "x.mp3", listOf("dir//")))
    }

    @Test
    fun `a miss passes the original path on so the video engine reports it`() {
        val root: File = newDir().also { it.writeResource("elsewhere/y.mp3") }

        assertEquals("x.mp3", opened(isolatedLoader(root), "x.mp3", listOf("a", "b")))
    }

    @Test
    fun `a blank path is refused before the class path and the video engine`() {
        val root: File = newDir().also { it.writeResource("x.mp3") }
        val loader = isolatedLoader(root)
        // control: the root resource is findable, so the refusals below are not lookup misses
        assertEquals("x.mp3", opened(loader, "x.mp3"))

        val cases: List<Pair<String, List<String>>> = listOf("" to listOf(""), "/" to emptyList(), "///" to emptyList(), "  " to emptyList())
        for ((path: String, prefixes: List<String>) in cases) {
            val video = FakeVideoPlaybackEngine()
            val engine = bridgeOver(video, loader, prefixes, mapFailure = { cause: Throwable -> cause })
            assertFailsWith<IllegalArgumentException>("path '$path'") { runBlocking { engine.load(AudioSource.Asset(path)) } }
            assertEquals(emptyList(), video.loadedSources, "path '$path' reached the video engine")
        }
    }

    @Test
    fun `the prefix list is copied when the engine is built`() {
        val root: File = newDir().also { it.writeResource("late/x.mp3") }
        val directories: MutableList<String> = mutableListOf("early")
        val video = FakeVideoPlaybackEngine()
        val engine = bridgeOver(video, isolatedLoader(root), directories)
        directories += "late"

        runBlocking { engine.load(AudioSource.Asset("x.mp3")) }

        assertEquals(VideoSource.Asset("x.mp3"), video.loadedSources.single())
    }

    @Test
    fun `resolution runs off the caller thread on the IO dispatcher`() {
        val root: File = newDir().also { it.writeResource("x.mp3") }
        val threads: MutableList<String> = mutableListOf()
        val spying = object : ClassLoader(isolatedLoader(root)) {
            override fun getResource(name: String): URL? {
                synchronized(threads) { threads += Thread.currentThread().name }
                return super.getResource(name)
            }
        }
        val callerThread: String = Thread.currentThread().name

        opened(spying, "x.mp3")

        assertTrue(threads.isNotEmpty())
        assertTrue(threads.none { it == callerThread }, "resolved on the caller thread: $threads")
    }

    @Test
    fun `files and remotes never touch the class loader`() = runBlocking {
        var touched = 0
        val spying = object : ClassLoader(null) {
            override fun getResource(name: String): URL? {
                touched++
                return null
            }
        }
        val engine = bridgeOver(FakeVideoPlaybackEngine(), spying)

        engine.load(AudioSource.File("a.mp3"))
        engine.load(AudioSource.Remote("https://example.test/a.mp3"))

        assertEquals(0, touched)
    }
}
