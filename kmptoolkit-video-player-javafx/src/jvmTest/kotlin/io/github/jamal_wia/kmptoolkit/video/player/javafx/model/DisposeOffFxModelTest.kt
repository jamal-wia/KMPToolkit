package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoFrame
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.javafx.FxHost
import io.github.jamal_wia.kmptoolkit.video.player.javafx.FxPlayback
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeBackend
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeStatus
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/**
 * Where the native free of a player may leave the FX thread ([FxHost.offFx]): only for a player that never became ready (a load that gave
 * up, the case of a network source whose body stalled). A player that was ready is freed in place, because the FX thread still has tasks of
 * OpenJFX queued for it and a free that runs beside them hands them a native half that is gone (a `NullPointerException` on the FX thread in
 * the storm tests on Windows).
 */
@OptIn(ToolkitInternalApi::class)
class DisposeOffFxModelTest {

    private class QuietSink : FxPlayback.Sink {
        override fun onTimes(durationMs: Long, positionMs: Long, bufferedMs: Long) = Unit
        override fun onSeekApplied() = Unit
        override fun onVideoSize(size: VideoSize?) = Unit
        override fun onBuffering(isBuffering: Boolean) = Unit
        override fun onCompleted() = Unit
        override fun onFailed(cause: Throwable) = Unit
        override fun onFrame(frame: VideoFrame) = Unit
    }

    private fun FxModelScope.backendCountingOffFx(script: StatusScript, offFxCalls: AtomicInteger): Pair<ComposedBackend, NativeBackend> {
        val composed: ComposedBackend = composeAll(ScriptedBackend(host, script = script))
        val backend: NativeBackend = object : NativeBackend by composed {
            override val host: FxHost = object : FxHost by composed.host {
                override fun offFx(block: () -> Unit) {
                    offFxCalls.incrementAndGet()
                    block()
                }
            }
        }
        return composed to backend
    }

    @Test
    fun aPlayerThatWasReadyIsFreedInPlace() = fxModel {
        val offFxCalls = AtomicInteger()
        val (composed, backend) = backendCountingOffFx(StatusScript(), offFxCalls)
        val playback: FxPlayback = runBlocking {
            val opening = async { FxPlayback.open("scripted:${TestClip.ASSET}", QuietSink(), 30, 15_000L, backend, onCreated = {}) }
            while (!opening.isCompleted) {
                host.runUntilIdle()
                yield()
            }
            opening.await()
        }
        advanceBy(50)
        playback.dispose()
        advanceBy(50)
        assertEquals(NativeStatus.DISPOSED, composed.last.player.status)
        assertEquals(0, offFxCalls.get(), "a player that was ready was freed off the FX thread")
    }

    @Test
    fun aPlayerThatNeverBecameReadyIsFreedOffTheFxThread() = fxModel {
        val offFxCalls = AtomicInteger()
        val (composed, backend) = backendCountingOffFx(StatusScript().neverReady(), offFxCalls)
        val thrown: Throwable? = runBlocking {
            val opening = async { runCatching { FxPlayback.open("scripted:${TestClip.ASSET}", QuietSink(), 30, 300L, backend, onCreated = {}) } }
            while (!opening.isCompleted) {
                host.runUntilIdle()
                advanceBy(1)
                yield()
            }
            opening.await().exceptionOrNull()
        }
        advanceBy(50)
        assertEquals(true, thrown != null, "the premise: the load gave up")
        assertEquals(NativeStatus.DISPOSED, composed.last.player.status)
        assertEquals(1, offFxCalls.get(), "the half-built player was not freed through offFx")
    }
}
