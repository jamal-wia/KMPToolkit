package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.util.concurrent.Callable
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Runs inside a class loader that cannot see OpenJFX (see [JavaFxAudioNoRuntimeTest]), as an app without the OpenJFX
 * jars would: creating the player must not touch JavaFX, the failure arrives as a typed [PlayerState.Error] from
 * prepare, the probe answers `false` without throwing, and no video type reaches the caller.
 */
internal class NoJavaFxAudioScenario : Callable<String> {

    override fun call(): String {
        assertFailsWith<ClassNotFoundException>("OpenJFX is visible to the scenario") {
            Class.forName("javafx.scene.media.MediaPlayer", false, javaClass.classLoader)
        }

        val player: AudioPlayer = createJavaFxAudioPlayer()
        try {
            assertEquals(PlayerState.Idle, player.stateFlow.value)
            repeat(2) { attempt: Int ->
                // The second attempt is answered from the remembered failure, not by a retry.
                runBlocking { withTimeout(10_000L) { player.prepare(AudioSource.Asset(ASSET)) } }
                val state: PlayerState = player.stateFlow.value
                assertIs<PlayerState.Error>(state, "attempt $attempt: $state")
                val cause: Throwable = state.cause
                assertIs<JavaFxAudioPlayerException.RuntimeUnavailable>(cause)
                assertIs<ClassNotFoundException>(cause.cause, "cause ${cause.cause}")
                var link: Throwable? = cause
                var depth = 0
                while (link != null && depth++ < 20) {
                    assertFalse(".video." in link::class.java.name, "a video type escaped: ${link::class.java.name}")
                    link = link.cause
                }
            }
            assertFalse(isJavaFxAudioPlayerAvailable())
        } finally {
            player.release()
        }
        return PASSED
    }

    companion object {
        const val PASSED: String = "passed"
        const val ASSET: String = "tone-440hz-1s.mp3"
    }
}
