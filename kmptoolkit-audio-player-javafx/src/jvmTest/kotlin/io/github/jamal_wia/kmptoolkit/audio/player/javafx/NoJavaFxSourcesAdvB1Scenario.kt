package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.util.concurrent.Callable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Runs inside a class loader that cannot see OpenJFX (see [NoJavaFxSourcesAdvB1Test]). Every kind of odd source ends
 * typed: the guide's "Errors" list names `RuntimeUnavailable`, `FileNotFoundException` and `IllegalArgumentException`,
 * and nothing else (no `NoClassDefFoundError`, no `ClassNotFoundException`) may be the cause.
 */
internal class NoJavaFxSourcesAdvB1Scenario : Callable<String> {

    override fun call(): String {
        val sources: List<AudioSource> = listOf(
            AudioSource.File("/nonexistent/kmptoolkit/b1.mp3"),
            AudioSource.File("   "),
            AudioSource.Remote(""),
            AudioSource.Remote("https://example.invalid/b1.mp3"),
            AudioSource.Remote("not a url at all"),
            AudioSource.Asset(""),
            AudioSource.Asset("/"),
            AudioSource.Asset("absent.mp3"),
        )
        val player: AudioPlayer = createJavaFxAudioPlayer()
        val report: MutableList<String> = mutableListOf()
        try {
            for (source in sources) {
                runBlocking { withTimeout(10_000L) { player.prepare(source) } }
                val state: PlayerState = player.stateFlow.value
                val cause: Throwable? = (state as? PlayerState.Error)?.cause
                val typed: Boolean = cause is JavaFxAudioPlayerException.RuntimeUnavailable ||
                    cause is java.io.FileNotFoundException || cause is IllegalArgumentException
                if (!typed) report += "$source -> $state / $cause"
            }
        } finally {
            player.release()
        }
        return if (report.isEmpty()) PASSED else report.joinToString("; ")
    }

    companion object {
        const val PASSED: String = "passed"
    }
}
