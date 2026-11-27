package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Callable
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Runs inside a class loader that sees only part of OpenJFX (see [PartialJavaFxAdvB5Test]): [missingClass] cannot be
 * loaded although the other OpenJFX jars are visible. The toolkit is never started: the missing class makes the runtime
 * check fail before (media) or while (graphics) it would be.
 */
internal abstract class PartialJavaFxAdvB5Scenario(private val missingClass: String) : Callable<String> {

    override fun call(): String {
        assertFailsWith<ClassNotFoundException>("$missingClass is visible to the scenario") {
            Class.forName(missingClass, false, javaClass.classLoader)
        }
        // control: some other part of OpenJFX is visible, so this is a partial runtime and not the empty one
        Class.forName("javafx.beans.property.SimpleStringProperty", false, javaClass.classLoader)

        val player: AudioPlayer = createJavaFxAudioPlayer()
        try {
            val sources: List<AudioSource> = listOf(
                AudioSource.Asset(ASSET),
                AudioSource.File("/nonexistent/clip.mp3"),
                AudioSource.Remote("https://example.invalid/clip.mp3"),
                AudioSource.Asset(ASSET),
            )
            sources.forEachIndexed { index: Int, source: AudioSource ->
                runBlocking { withTimeout(10_000L) { player.prepare(source) } }
                val state: PlayerState = player.stateFlow.value
                // A local file that does not exist is reported by the engine itself, before JavaFX is asked.
                assertIs<PlayerState.Error>(state, "source $index $source: $state")
                val cause: Throwable = state.cause
                if (source is AudioSource.File) {
                    assertTrue(
                        cause is JavaFxAudioPlayerException.RuntimeUnavailable || cause is java.io.FileNotFoundException,
                        "source $index: $cause",
                    )
                } else {
                    assertIs<JavaFxAudioPlayerException.RuntimeUnavailable>(cause, "source $index: $cause")
                }
                val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
                var link: Throwable? = cause
                while (link != null && seen.add(link)) {
                    assertFalse(".video." in link.javaClass.name, "a video type escaped: ${link.javaClass.name}")
                    link = link.cause
                }
            }
            assertEquals(false, isJavaFxAudioPlayerAvailable())
            assertEquals(false, isJavaFxAudioPlayerAvailable())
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

/** `javafx.media` is missing, graphics and base are there. */
internal class MediaMissingAdvB5Scenario : PartialJavaFxAdvB5Scenario("javafx.scene.media.MediaPlayer")

/** `javafx.graphics` is missing, media and base are there: the runtime check passes and the toolkit start fails. */
internal class GraphicsMissingAdvB5Scenario : PartialJavaFxAdvB5Scenario("javafx.application.Platform")
