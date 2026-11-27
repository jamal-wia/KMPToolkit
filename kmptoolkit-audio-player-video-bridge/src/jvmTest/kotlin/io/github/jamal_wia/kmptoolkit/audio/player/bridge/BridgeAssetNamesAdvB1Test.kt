package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Adversarial round 1, unit B, character catalogue. `VideoBackedPlaybackEngine` KDoc: "when none does the stripped
 * path is passed on so that the video engine reports the missing file". A name no class loader can look up must
 * therefore not turn into a failure of the lookup itself: it reaches the video engine, stripped, exactly once.
 */
class BridgeAssetNamesAdvB1Test {

    private val dirs: MutableList<File> = mutableListOf()

    @AfterTest
    fun cleanUp() {
        dirs.forEach { dir: File -> dir.deleteRecursively() }
    }

    private fun newDir(): File = privateDir().also { dirs += it }

    private val awkward: List<String> = listOf(
        "\uD800lone-high.mp3",
        "lone-low\uDC00.mp3",
        "nul\u0000byte.mp3",
        "back\\slash.mp3",
        "trailing-dot.",
        "...",
        "a/../b.mp3",
        "./tone.mp3",
        "with space and é́.mp3",
        "🎵 note.mp3",
        "x".repeat(300) + ".mp3",
        "tab\there.mp3",
        "new\nline.mp3",
        "percent%zz.mp3",
        "%",
        "?query=1",
        "#fragment",
        "dir//double.mp3",
    )

    @Test
    fun `an unreadable name reaches the video engine as the stripped path and never fails the lookup`() {
        val root: File = newDir()
        root.writeResource("sounds/present.mp3")
        val jar = File(newDir(), "assets.jar")
        buildJar(jar, listOf("sounds/present.mp3"))
        for ((label, loader) in listOf("dir" to isolatedLoader(root), "jar" to jarLoader(jar))) {
            for (name in awkward) {
                val video = ScriptedVideoEngine()
                val engine: PlaybackEngine = bridgeOver(video, loader, listOf("sounds", "missing"))
                val thrown: Throwable? = runCatching { runBlocking { engine.load(AudioSource.Asset("/$name")) } }
                    .exceptionOrNull()
                assertEquals(null, thrown, "$label: the lookup of ${name.map { it.code }} failed with $thrown")
                assertEquals(1, video.loaded.size, "$label: ${name.map { it.code }} reached the engine once")
                val path: String = (video.loaded.single() as VideoSource.Asset).path
                assertTrue(path.endsWith(name.trimStart('/')), "$label: the path lost its tail: $path")
            }
            // control: the harness finds a name that exists, so the loop above could have failed
            val video = ScriptedVideoEngine()
            runBlocking { bridgeOver(video, loader, listOf("sounds")).load(AudioSource.Asset("present.mp3")) }
            assertEquals("sounds/present.mp3", (video.loaded.single() as VideoSource.Asset).path, "$label control")
        }
    }

    @Test
    fun `a list of directories changed after creation does not change the lookup`() {
        val root: File = newDir()
        root.writeResource("late/tone.mp3")
        val dirsList: MutableList<String> = mutableListOf("early")
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video, isolatedLoader(root), dirsList)
        dirsList += "late"
        runBlocking { engine.load(AudioSource.Asset("tone.mp3")) }
        assertEquals("tone.mp3", (video.loaded.single() as VideoSource.Asset).path, "the late prefix was honoured")
        val control = ScriptedVideoEngine()
        runBlocking { bridgeOver(control, isolatedLoader(root), listOf("early", "late")).load(AudioSource.Asset("tone.mp3")) }
        assertEquals("late/tone.mp3", (control.loaded.single() as VideoSource.Asset).path, "control: a list given at creation works")
    }

    /** KDoc: "the first that exists is opened": non-ASCII and non-BMP names under a prefix are found in a dir and a jar. */
    @Test
    fun `non ASCII names under a prefix are found in a directory and in a jar`() {
        val names: List<String> = listOf("\uD83C\uDFB5 note.mp3", "\u65E5\u672C\u8A9E.mp3", "e\u0301.mp3", "\u00F1 \u00FC.mp3", "\uD835\uDD38\uD835\uDD39.mp3")
        val root: File = newDir()
        names.forEach { root.writeResource("sounds/$it") }
        val jar = File(newDir(), "unicode.jar")
        buildJar(jar, names.map { "sounds/$it" })
        for ((label, loader) in listOf("dir" to isolatedLoader(root), "jar" to jarLoader(jar))) {
            for (name in names) {
                val video = ScriptedVideoEngine()
                runBlocking { bridgeOver(video, loader, listOf("sounds")).load(AudioSource.Asset(name)) }
                assertEquals("sounds/$name", (video.loaded.single() as VideoSource.Asset).path, "$label ${name.map { it.code }}")
            }
        }
    }
}
