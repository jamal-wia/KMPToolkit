package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import kotlin.test.Test
import kotlin.test.assertIs
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 1, unit B, character catalogue. `VlcAudioPlayerException` KDoc: everything else arrives as the
 * platform reported it, "an `IllegalArgumentException` for a blank path or URL". A source that is blank after the
 * bridge strips its leading slashes counts as blank, and no libVLC is needed to say so.
 */
class VlcBlankSourcesAdvB1Test {

    private fun stateAfterPrepare(source: AudioSource): PlayerState {
        val player: AudioPlayer = createVlcjAudioPlayer()
        try {
            runBlocking { withTimeout(HANG_MS) { player.prepare(source) } }
            return player.stateFlow.value
        } finally {
            player.release()
        }
    }

    @Test
    fun `a source that is blank is rejected as an illegal argument without libVLC`() {
        val blanks: List<AudioSource> = listOf(
            AudioSource.Remote(""),
            AudioSource.Remote("   "),
            AudioSource.File("   "),
        )
        for (source in blanks) {
            val state: PlayerState = stateAfterPrepare(source)
            assertIs<PlayerState.Error>(state, "$source ended in $state")
            assertIs<IllegalArgumentException>(state.cause, "$source cause ${state.cause}")
        }
        // control: a non-blank missing file ends differently, so the loop above can tell the cases apart
        val missing: PlayerState = stateAfterPrepare(AudioSource.File("/nonexistent/kmptoolkit/b1.mp3"))
        assertIs<PlayerState.Error>(missing)
        assertIs<java.io.FileNotFoundException>(missing.cause)
    }
}
