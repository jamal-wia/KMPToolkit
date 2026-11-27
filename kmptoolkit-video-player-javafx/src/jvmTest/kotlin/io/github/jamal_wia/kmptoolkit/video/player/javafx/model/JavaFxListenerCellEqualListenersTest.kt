package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `setListener` replaces the listener even when the new one is `equals()` to the old one: a data-class listener
 * is equal to its twin, yet only the second must receive the events afterwards (the old one is replaced, as it was
 * when the field was a plain volatile). Virtual time on the model's FX thread, no JavaFX toolkit.
 */
class JavaFxListenerCellEqualListenersTest {

    /** Equal to every other instance (data class, same constructor value); the counter is not part of equality. */
    private data class EqualListener(val key: String) : VideoPlaybackEngineListener {
        var completed: Int = 0

        override fun onCompleted() {
            completed++
        }

        override fun onFailed(cause: Throwable) = Unit

        override fun onBufferingChanged(isBuffering: Boolean) = Unit

        override fun onVideoSizeChanged(size: VideoSize?) = Unit
    }

    @Test
    fun anEqualButDistinctListenerReplacesTheFirstAndOnlyTheSecondGetsTheEvent() = fxModel {
        val scripted = ScriptedBackend(host)
        val backend = TimedBackend(hazardBackend(scripted))
        val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
        val first = EqualListener("same")
        val second = EqualListener("same")
        assertEquals(first, second, "the premise: the two listeners are equal")
        engine.setListener(first)
        engine.setListener(second)

        load(engine, VideoSource.Asset("red-64x48-3s.mp4"))
        engine.start()
        advanceBy(500)
        engine.seekTo(1_540L)
        runUntilIdle()

        assertEquals(0, first.completed, "the replaced listener must not receive the completion")
        assertEquals(1, second.completed, "the current listener receives the completion once")
        engine.release()
    }
}
