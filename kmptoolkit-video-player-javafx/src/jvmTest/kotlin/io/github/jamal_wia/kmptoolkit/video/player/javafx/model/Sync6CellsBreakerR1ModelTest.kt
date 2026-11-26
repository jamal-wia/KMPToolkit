package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.FxPlayback
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import java.lang.reflect.Field
import java.lang.reflect.Method
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * Breaker tests of the 7.0.0 SYNC-6 review (round 1) against the JavaFX engine's state cells: a state flow drops a
 * write equal to its value, which a volatile field never did. Each case writes equal values on purpose and checks that
 * the engine still behaves as it did with the volatile fields. Virtual time on the model's FX thread, no toolkit.
 */
class Sync6CellsBreakerR1ModelTest {

    /** Equal to every instance with the same key; the counter is not part of equality. */
    private data class EqualListener(val key: String) : VideoPlaybackEngineListener {
        var completed: Int = 0

        override fun onCompleted() {
            completed++
        }

        override fun onFailed(cause: Throwable) = Unit

        override fun onBufferingChanged(isBuffering: Boolean) = Unit

        override fun onVideoSizeChanged(size: VideoSize?) = Unit
    }

    private fun FxModelScope.newEngine(): JavaFxVideoEngine {
        val backend = TimedBackend(hazardBackend(ScriptedBackend(host)))
        return JavaFxVideoEngine(runtime = {}, backend = { backend })
    }

    private fun FxModelScope.playToTheEnd(engine: JavaFxVideoEngine) {
        engine.start()
        advanceBy(500)
        engine.seekTo(1_540L)
        runUntilIdle()
    }

    /** A, then an equal B, then the same A again: the cell must hold A at the end, not B and not a stale A slot. */
    @Test
    fun theFirstListenerSetAgainAfterAnEqualTwinIsTheOnlyOneThatHearsTheEvent() = fxModel {
        val engine: JavaFxVideoEngine = newEngine()
        val a = EqualListener("same")
        val b = EqualListener("same")
        engine.setListener(a)
        engine.setListener(b)
        engine.setListener(a)

        load(engine, VideoSource.Asset("red-64x48-3s.mp4"))
        playToTheEnd(engine)

        assertEquals(1, a.completed, "the listener set last hears the completion")
        assertEquals(0, b.completed, "the replaced equal twin must not hear it")
        engine.release()
    }

    /** null after an equal pair: nobody hears anything (the null write is a fresh slot too, never a dropped write). */
    @Test
    fun aNullListenerAfterTwoEqualListenersSilencesBoth() = fxModel {
        val engine: JavaFxVideoEngine = newEngine()
        val a = EqualListener("same")
        val b = EqualListener("same")
        engine.setListener(a)
        engine.setListener(b)
        engine.setListener(null)

        load(engine, VideoSource.Asset("red-64x48-3s.mp4"))
        playToTheEnd(engine)

        assertEquals(0, a.completed, "the first listener was replaced")
        assertEquals(0, b.completed, "the second listener was replaced by null")
        engine.release()
    }

    /**
     * A volume written twice (the second write is equal, so the cell stores nothing) and then changed and changed back
     * before the load: the re-apply after the load must give the native player the last value.
     */
    @Test
    fun equalAndRevertedVolumeWritesBeforeTheLoadReachTheNativePlayer() = fxModel {
        val engine: JavaFxVideoEngine = newEngine()
        engine.setVolume(0.25f)
        engine.setVolume(0.25f)
        engine.setVolume(0.75f)
        engine.setVolume(0.25f)

        load(engine, VideoSource.Asset("red-64x48-3s.mp4"))
        val inspected: FxPlayback.Inspection? = inspect(engine)

        assertEquals(0.25, inspected?.volume ?: Double.NaN, 1e-6, "the volume re-applied after the load")
        engine.release()
    }

    /**
     * The reflection helpers of six suites read the session's player through `getPlayback` since the field became a cell.
     * The getter must answer what the field answered: the engine's active player while open, and still the same player
     * after release (close never cleared the field).
     */
    @Test
    fun theSessionPlaybackGetterAnswersWhatTheOldFieldHeldBeforeAndAfterRelease() = fxModel {
        val engine: JavaFxVideoEngine = newEngine()
        load(engine, VideoSource.Asset("red-64x48-3s.mp4"))

        val sessionField: Field = JavaFxVideoEngine::class.java.getDeclaredField("session").apply { isAccessible = true }
        val session: Any = checkNotNull(sessionField.get(engine)) { "no session after the load" }
        val getter: Method = session.javaClass.getDeclaredMethod("getPlayback").apply { isAccessible = true }
        val activePlayback: Method = JavaFxVideoEngine::class.java.getDeclaredMethod("activePlayback").apply { isAccessible = true }

        val throughGetter: Any = checkNotNull(getter.invoke(session)) { "the getter has no player after the load" }
        assertSame(activePlayback.invoke(engine), throughGetter, "the getter and the engine see the same player")

        engine.release()
        runUntilIdle()
        assertSame(throughGetter, getter.invoke(session), "release leaves the closed session's player in place, as the field did")
    }

    private fun FxModelScope.inspect(engine: JavaFxVideoEngine): FxPlayback.Inspection? = runBlocking {
        val inspecting = async { engine.inspectPlayback() }
        while (!inspecting.isCompleted) {
            host.runUntilIdle()
            yield()
        }
        inspecting.await()
    }
}
