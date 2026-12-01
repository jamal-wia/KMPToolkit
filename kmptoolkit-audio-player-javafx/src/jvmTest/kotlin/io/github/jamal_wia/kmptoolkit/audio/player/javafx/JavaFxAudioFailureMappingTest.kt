package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoPlayerException
import java.io.FileNotFoundException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException

/**
 * The failure-mapping table of the JavaFX audio engine (plan 3.7). The video exceptions have internal constructors, so
 * the tests build them by reflection: the constructor of a Kotlin `internal` class is public in the bytecode.
 */
class JavaFxAudioFailureMappingTest {

    private fun runtimeUnavailable(cause: Throwable): JavaFxVideoPlayerException.RuntimeUnavailable =
        JavaFxVideoPlayerException.RuntimeUnavailable::class.java
            .getDeclaredConstructor(Throwable::class.java)
            .newInstance(cause)

    private fun loadTimedOut(timeoutMs: Long): JavaFxVideoPlayerException.LoadTimedOut =
        JavaFxVideoPlayerException.LoadTimedOut::class.java
            .getDeclaredConstructor(Long::class.javaPrimitiveType)
            .newInstance(timeoutMs)

    private fun causeChainHasNoVideoType(failure: Throwable) {
        var current: Throwable? = failure
        var depth = 0
        while (current != null && depth++ < 20) {
            val name: String = current::class.qualifiedName.orEmpty()
            assertFalse(".video." in name, "a video type escaped: $name in the chain of $failure")
            current = current.cause
        }
    }

    @Test
    fun `a missing runtime maps to the audio RuntimeUnavailable carrying the original cause`() {
        val original = ClassNotFoundException("javafx.scene.media.MediaPlayer")
        val mapped: Throwable = mapJavaFxFailure(runtimeUnavailable(original))
        assertIs<JavaFxAudioPlayerException.RuntimeUnavailable>(mapped)
        assertSame(original, mapped.cause)
        causeChainHasNoVideoType(mapped)
    }

    @Test
    fun `a load time out of the engine maps to the common load time out exception`() {
        val mapped: Throwable = mapJavaFxFailure(loadTimedOut(1_500L))
        assertIs<AudioPlayerLoadTimeoutException>(mapped)
        assertEquals(1_500L.milliseconds, mapped.timeout)
        causeChainHasNoVideoType(mapped)
    }

    @Test
    fun `a released video player maps to the audio released exception`() {
        val mapped: Throwable = mapJavaFxFailure(VideoPlayerReleasedException())
        assertIs<AudioPlayerReleasedException>(mapped)
        causeChainHasNoVideoType(mapped)
    }

    @Test
    fun `every other failure passes unchanged`() {
        val missing = FileNotFoundException("no such file")
        val blank = IllegalArgumentException("blank path")
        val cancellation = CancellationException("cancelled")
        assertSame(missing, mapJavaFxFailure(missing))
        assertSame(blank, mapJavaFxFailure(blank))
        assertSame(cancellation, mapJavaFxFailure(cancellation))
    }

    @Test
    fun `the audio runtime unavailable type carries a diagnostic message`() {
        val mapped = JavaFxAudioPlayerException.RuntimeUnavailable(IllegalStateException("no display"))
        assertTrue(mapped.message.orEmpty().contains("no display"), "message ${mapped.message}")
        assertIs<JavaFxAudioPlayerException>(mapped)
    }
}
