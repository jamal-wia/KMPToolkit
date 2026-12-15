package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.TestRule

/**
 * The real engine where libVLC cannot be used, on every machine: whether or not a VLC is installed here, a libVLC that
 * refuses its arguments reaches the same typed failure as a missing one (the video engine reports both as
 * `VlcUnavailableException`), so this default-gate test cannot depend on the host. Creating the player and asking the
 * probe touch no libVLC code that can throw.
 */
class VlcAudioNoVlcTest {

    @get:Rule
    val hangDump: TestRule = HangDump.rule()

    private fun videoTypesInChain(failure: Throwable): List<String> {
        val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
        val leaked: MutableList<String> = mutableListOf()
        var current: Throwable? = failure
        while (current != null && seen.add(current)) {
            if (current.javaClass.name.startsWith("io.github.jamal_wia.kmptoolkit.video.")) leaked += current.javaClass.name
            current = current.cause
        }
        return leaked
    }

    @Test
    fun `the probe never throws and answers the same twice`() {
        val first: Boolean = isVlcAudioPlayerAvailable()
        assertEquals(first, isVlcAudioPlayerAvailable())
    }

    @Test
    fun `a player whose libVLC refuses its arguments reports Unavailable from prepare and stays usable`() {
        val directory: File = AudioClips.privateDirectory()
        // A player that never prepared successfully: no libVLC player was created, so release needs no VLC either.
        val player: AudioPlayer = createVlcjAudioPlayer(vlcArgs = listOf("--kmptoolkit-no-such-libvlc-option"))
        try {
            val file: File = AudioClips.copyTo(directory, AudioClips.MP3)
            assertEquals(PlayerState.Idle, player.stateFlow.value)
            repeat(2) { attempt: Int ->
                runBlocking { withTimeout(HANG_MS) { player.prepare(AudioSource.File(file.absolutePath)) } }
                val state: PlayerState = player.stateFlow.value
                assertIs<PlayerState.Error>(state, "attempt $attempt: $state")
                assertIs<VlcAudioPlayerException.Unavailable>(state.cause, "attempt $attempt: ${state.cause}")
                assertEquals(emptyList(), videoTypesInChain(state.cause), "chain of ${state.cause}")
            }
        } finally {
            player.release()
            directory.deleteRecursively()
        }
    }

    @Test
    fun `a missing file is reported as such whether or not VLC is there`() {
        val player: AudioPlayer = createVlcjAudioPlayer()
        try {
            runBlocking { withTimeout(HANG_MS) { player.prepare(AudioSource.File("/nonexistent/kmptoolkit/clip.mp3")) } }
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state)
            assertIs<java.io.FileNotFoundException>(state.cause, "cause ${state.cause}")
        } finally {
            player.release()
        }
    }
}
