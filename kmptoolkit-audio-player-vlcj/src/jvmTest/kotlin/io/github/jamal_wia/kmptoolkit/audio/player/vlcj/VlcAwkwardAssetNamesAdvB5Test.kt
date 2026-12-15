package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.testsupport.TestHost
import java.io.File
import java.io.FileNotFoundException
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 5, unit B, character hostile-engine: the whole chain bridge to vlcj video engine, for asset names a
 * class loader percent-encodes. Without libVLC (the VLC of this machine does not match the JVM) the vlcj engine resolves
 * the asset BEFORE it looks for libVLC, so "the source was found and opened" is observable as an end state of
 * `Unavailable` and not `FileNotFoundException`.
 *
 * Sentences checked: (AudioSource.Asset / factory KDoc) "`AudioSource.Asset` paths as classpath resources", "an asset
 * inside a jar is copied to a temporary file for VLC", the bridge's "the first that exists is opened"; VlcAudioPlayerException
 * "a `FileNotFoundException` for an `AudioSource.File` or `AudioSource.Asset` that does not exist": an asset that exists is
 * never reported missing, whatever its name.
 */
class VlcAwkwardAssetNamesAdvB5Test {

    private val names: List<String> = listOf(
        "plain.ext5b",
        "with space.ext5b",
        "hash#tag.ext5b",
        "percent%20literal.ext5b",
        "percent%.ext5b",
        "plus+sign.ext5b",
        "question?mark.ext5b",
        "semi;colon&amp=eq.ext5b",
        "brackets[1]{2}.ext5b",
        "caret^pipe|tick`quote'dq.ext5b",
        "café.ext5b",
        "café.ext5b",
        "тест.ext5b",
        "🎵note.ext5b",
        "tilde~at@dollar\$comma,.ext5b",
        "dots..in...name.ext5b",
        "UPPER.EXT5B",
        "noext5b",
    )

    /**
     * The names this host can hold as files (Windows has none with `?`, `|`, `"` and the like); the jar cases carry
     * every name on every host.
     */
    private val hostNames: List<String> = names.filter { TestHost.isValidHostFileName(it) }

    private fun tempDirectory(): File =
        // timing-hygiene-ignore: TH4 private-dir the test deletes it in its finally block
        Files.createTempDirectory("kmptoolkit-b5-names-").toFile()

    private fun prepareError(loader: ClassLoader, path: String, directories: List<String>): Throwable {
        return HangDump.guard("create, prepare and release asset $path") {
            val player: AudioPlayer = createVlcjAudioPlayer(classLoader = loader, assetDirectories = directories)
            try {
                runBlocking { withTimeout(10_000L) { player.prepare(AudioSource.Asset(path)) } }
                val state: PlayerState = player.stateFlow.value
                assertIs<PlayerState.Error>(state, "$path: $state")
                state.cause
            } finally {
                player.release()
            }
        }
    }

    private fun check(loader: ClassLoader, kind: String, prefix: String?, checked: List<String> = names) {
        val failures: MutableList<String> = mutableListOf()
        for (name in checked) {
            val requested: String = if (prefix == null) name else name
            val directories: List<String> = if (prefix == null) emptyList() else listOf(prefix)
            val cause: Throwable = prepareError(loader, requested, directories)
            if (cause is FileNotFoundException || cause is IllegalArgumentException) {
                failures += "$kind '$name' (prefix $prefix): $cause"
            }
        }
        assertTrue(failures.isEmpty(), "existing assets reported missing:\n" + failures.joinToString("\n"))
    }

    @Test
    fun `an asset that is missing is reported missing (control)`() {
        val root: File = tempDirectory()
        try {
            val cause: Throwable = prepareError(URLClassLoader(arrayOf(root.toURI().toURL()), null), "absent.ext5b", emptyList())
            assertIs<FileNotFoundException>(cause, "control: a missing asset must be reported missing, got $cause")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `every awkward name in a directory loader is found end to end`() {
        val root: File = tempDirectory()
        try {
            for (name in hostNames) File(root, name).writeText("x")
            URLClassLoader(arrayOf(root.toURI().toURL()), null).use { check(it, "dir", null, hostNames) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `every awkward name in a jar loader is found end to end`() {
        val root: File = tempDirectory()
        try {
            val jar = File(root, "assets.jar")
            JarOutputStream(jar.outputStream()).use { out: JarOutputStream ->
                for (name in names) {
                    out.putNextEntry(JarEntry(name))
                    out.write(ByteArray(64) { 1 })
                    out.closeEntry()
                }
            }
            URLClassLoader(arrayOf(jar.toURI().toURL()), null).use { check(it, "jar", null) }
            assertEquals(
                emptyList(),
                root.parentFile.list { _: File, n: String -> n.endsWith(".ext5b") }?.toList().orEmpty(),
                "no temporary copy may stay in the temp directory",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `every awkward name under an awkward prefix in a jar loader is found end to end`() {
        val root: File = tempDirectory()
        try {
            val prefix = "sp ace/h#sh/%20/é/🎵"
            val jar = File(root, "assets.jar")
            JarOutputStream(jar.outputStream()).use { out: JarOutputStream ->
                for (name in names) {
                    out.putNextEntry(JarEntry("$prefix/$name"))
                    out.write(ByteArray(64) { 1 })
                    out.closeEntry()
                }
            }
            URLClassLoader(arrayOf(jar.toURI().toURL()), null).use { check(it, "jar+prefix", prefix) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `every awkward name under an awkward prefix in a directory loader is found end to end`() {
        val root: File = tempDirectory()
        try {
            val prefix = "sp ace/h#sh/%20/é/🎵"
            for (name in hostNames) File(root, "$prefix/$name").also { it.parentFile.mkdirs() }.writeText("x")
            URLClassLoader(arrayOf(root.toURI().toURL()), null).use { check(it, "dir+prefix", prefix, hostNames) }
        } finally {
            root.deleteRecursively()
        }
    }
}
