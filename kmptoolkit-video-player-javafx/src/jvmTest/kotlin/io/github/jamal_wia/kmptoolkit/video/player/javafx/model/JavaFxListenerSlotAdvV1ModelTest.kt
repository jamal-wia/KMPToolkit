package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeEvents
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeStatus
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Unit V round 1, D-9 in the JavaFX engine (`ListenerSlot`): "Installs the event sink, replacing any previous one"
 * (VideoPlaybackEngine.setListener), also when the replacement happens inside a callback of the listener it replaces and
 * the two are equal but distinct objects. Virtual time on the model's FX thread, no toolkit.
 */
class JavaFxListenerSlotAdvV1ModelTest {

    private class EqualListener(val name: String, val log: MutableList<String>) : VideoPlaybackEngineListener {
        var onBuffering: () -> Unit = {}
        override fun onCompleted() { log += "$name:completed" }
        override fun onFailed(cause: Throwable) { log += "$name:failed" }
        override fun onBufferingChanged(isBuffering: Boolean) {
            log += "$name:buffering=$isBuffering"
            onBuffering()
        }
        override fun onVideoSizeChanged(size: VideoSize?) { log += "$name:size=$size" }
        override fun equals(other: Any?): Boolean = other is EqualListener
        override fun hashCode(): Int = 0
    }

    private fun FxModelScope.rig(body: (JavaFxVideoEngine, ScriptedNativePlayer) -> Unit) {
        val backend: ComposedBackend = composeAll(ScriptedBackend(host, clip = ClipModel(durationMs = 60_000.0), script = StatusScript()), timeScript = TimeScript())
        val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
        load(engine, VideoSource.Asset(TestClip.ASSET))
        try {
            body(engine, backend.last.player)
        } finally {
            engine.release()
            advanceBy(50)
        }
    }

    @Test
    fun anEqualListenerInstalledInsideACallbackReplacesTheCallerForTheNextEvent() = fxModel {
        rig { engine, native ->
            val log: MutableList<String> = mutableListOf()
            val first = EqualListener("first", log)
            val second = EqualListener("second", log)
            first.onBuffering = { engine.setListener(second) }
            engine.setListener(first)
            engine.start()
            advanceBy(500)
            val events: NativeEvents = checkNotNull(native.events)
            onFx { events.onStatus(NativeStatus.STALLED) }
            onFx { events.onStatus(NativeStatus.PLAYING) }
            assertEquals(listOf("first:buffering=true", "second:buffering=false"), log.toList(), "the replaced listener hears nothing after the swap")
        }
    }

    @Test
    fun aListenerDetachedInsideACallbackHearsNothingMoreAndALaterEqualOneHearsTheRest() = fxModel {
        rig { engine, native ->
            val log: MutableList<String> = mutableListOf()
            val first = EqualListener("first", log)
            first.onBuffering = { engine.setListener(null) }
            engine.setListener(first)
            engine.start()
            advanceBy(500)
            val events: NativeEvents = checkNotNull(native.events)
            onFx { events.onStatus(NativeStatus.STALLED) }
            engine.setListener(EqualListener("late", log))
            onFx { events.onStatus(NativeStatus.PLAYING) }
            assertEquals(listOf("first:buffering=true", "late:buffering=false"), log.toList())
        }
    }
}
