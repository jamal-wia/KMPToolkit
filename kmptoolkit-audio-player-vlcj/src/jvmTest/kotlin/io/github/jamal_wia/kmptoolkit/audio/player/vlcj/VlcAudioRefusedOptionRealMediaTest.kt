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
 * The real libVLC of this machine refusing an unknown argument: the same contract as the seam test in
 * `VlcAudioNoVlcTest` (`prepare` ends in `PlayerState.Error` with `VlcAudioPlayerException.Unavailable`, no video type in
 * the chain, the player stays usable), through the real engine. It lives in the real-media tier because libVLC 3 on
 * Windows has been seen to wedge its JVM in this very call, and a wedged JVM must never be able to stall the default
 * gate (`jvmRealMediaTest` has a task timeout, see the module's build file).
 */
class VlcAudioRefusedOptionRealMediaTest {

    @get:Rule
    val hangDump: TestRule = HangDump.rule()

    @Test
    fun `a real libVLC that refuses its arguments reports Unavailable from prepare and stays usable`() {
        assumeVlc()
        val directory: File = AudioClips.privateDirectory()
        val player: AudioPlayer = createVlcjAudioPlayer(vlcArgs = listOf("--kmptoolkit-no-such-libvlc-option"))
        try {
            val file: File = AudioClips.copyTo(directory, AudioClips.MP3)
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
}
