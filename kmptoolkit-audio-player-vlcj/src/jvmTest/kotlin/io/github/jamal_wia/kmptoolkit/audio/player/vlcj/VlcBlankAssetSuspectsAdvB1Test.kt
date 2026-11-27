package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 1, unit B, character catalogue. `VlcAudioPlayerException` KDoc: everything else arrives as the
 * platform reported it, "an `IllegalArgumentException` for a blank path or URL". A source that is blank after the
 * bridge strips its leading slashes counts as blank, and no libVLC is needed to say so.
 */
class VlcBlankAssetSuspectsAdvB1Test {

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
    fun `a blank asset path is rejected as an illegal argument without libVLC`() {
        val blanks: List<AudioSource> = listOf(
            AudioSource.Asset(""),
            AudioSource.Asset("/"),
            AudioSource.Asset("///"),
            AudioSource.Asset("  "),
        )
        val wrong: List<String> = blanks.mapNotNull { source: AudioSource ->
            val state: PlayerState = stateAfterPrepare(source)
            val cause: Throwable? = (state as? PlayerState.Error)?.cause
            if (cause is IllegalArgumentException) null else "$source -> $state / $cause"
        }
        assertTrue(wrong.isEmpty(), "blank sources not reported as IllegalArgumentException: $wrong")
        // control: a non-blank missing file ends differently, so the loop above can tell the cases apart
        val missing: PlayerState = stateAfterPrepare(AudioSource.File("/nonexistent/kmptoolkit/b1.mp3"))
        assertIs<PlayerState.Error>(missing)
        assertIs<java.io.FileNotFoundException>(missing.cause)
    }
}
