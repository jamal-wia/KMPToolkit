package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 1, unit B, fixer test (advisor ruling on B5). `JavaFxAudioPlayerException` KDoc: "an
 * `IllegalArgumentException` for a blank path or URL". The bridge refuses a blank asset before the video engine, so no
 * toolkit start and no display are needed.
 */
class JavaFxBlankAssetFixAdvB1Test {

    private fun stateAfterPrepare(source: AudioSource): PlayerState {
        val player: AudioPlayer = createJavaFxAudioPlayer()
        try {
            runBlocking { withTimeout(HANG_MS) { player.prepare(source) } }
            return player.stateFlow.value
        } finally {
            player.release()
        }
    }

    @Test
    fun `a blank asset path is rejected as an illegal argument`() {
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

    private companion object {
        const val HANG_MS: Long = 10_000L
    }
}
