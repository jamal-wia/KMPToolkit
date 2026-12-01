package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 1, unit B, character catalogue. `VlcAudioPlayerException` KDoc: a load ends typed, as
 * `FileNotFoundException` for a file that does not exist, `Unavailable` when libVLC is missing, never a hang and never
 * a raw platform throwable of another kind. Odd files: a directory, an empty file, a path with a NUL character, a very
 * long path, a name with non-BMP characters. A prepare after each stays possible on the same player.
 */
class VlcOddFilesAdvB1Test {

    private val dirs: MutableList<File> = mutableListOf()

    @AfterTest
    fun cleanUp() {
        dirs.forEach { dir: File -> dir.deleteRecursively() }
    }

    private fun newDir(): File = AudioClipsDir.make().also { dirs += it }

    @Test
    fun `odd files end typed and leave the player usable`() {
        val root: File = newDir()
        val empty = File(root, "empty.mp3").also { it.writeBytes(ByteArray(0)) }
        val emoji = File(root, "🎵.mp3").also { it.writeBytes(byteArrayOf(1)) }
        val sources: Map<String, String> = mapOf(
            "directory" to root.path,
            "empty file" to empty.path,
            "non-BMP name" to emoji.path,
            "NUL in path" to File(root, "a\u0000b.mp3").path,
            "very long path" to File(root, "d/".repeat(2_000) + "x.mp3").path,
            "dot dot" to File(File(root, ".."), root.name + "/empty.mp3").path,
        )
        val player: AudioPlayer = createVlcjAudioPlayer()
        try {
            val outcomes: Map<String, String> = sources.mapValues { (label: String, path: String) ->
                runBlocking { withTimeout(HANG_MS) { player.prepare(AudioSource.File(path)) } }
                val state: PlayerState = player.stateFlow.value
                val cause: Throwable? = (state as? PlayerState.Error)?.cause
                assertTrue(
                    cause is java.io.FileNotFoundException || cause is VlcAudioPlayerException.Unavailable ||
                        cause is VlcAudioPlayerException.Playback,
                    "$label ended in $state / $cause",
                )
                cause!!.javaClass.simpleName
            }
            assertEquals(sources.keys, outcomes.keys, "control: every case produced an outcome")
            // control: the same player still reports a missing file normally
            runBlocking { withTimeout(HANG_MS) { player.prepare(AudioSource.File(File(root, "missing.mp3").path)) } }
            val last: PlayerState = player.stateFlow.value
            assertTrue(last is PlayerState.Error && last.cause is java.io.FileNotFoundException, "last: $last")
        } finally {
            player.release()
        }
    }

    private object AudioClipsDir {
        fun make(): File =
            // timing-hygiene-ignore: TH4 private-dir the test deletes it in its cleanUp
            Files.createTempDirectory("kmptoolkit-vlc-odd-").toFile()
    }
}
