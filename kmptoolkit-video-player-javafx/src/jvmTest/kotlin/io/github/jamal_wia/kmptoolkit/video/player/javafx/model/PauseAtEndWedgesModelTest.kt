package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoFrame
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.javafx.FxHost
import io.github.jamal_wia.kmptoolkit.video.player.javafx.FxPlayback
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeBackend
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/**
 * A host where a `pause()` between the end of the source and the next seek breaks the player
 * ([FxHost.pauseAtEndWedges], OpenJFX on Windows): the ended player is never paused, and the first seek from the end
 * pauses it, and the position is given once more before the player plays. The exact native calls are asserted; the behaviour of the real player
 * that asks for them was measured on Windows (docs, platform notes).
 */
@OptIn(ToolkitInternalApi::class)
class PauseAtEndWedgesModelTest {

    private class CountingSink : FxPlayback.Sink {
        var completed: Int = 0
            private set

        override fun onTimes(durationMs: Long, positionMs: Long, bufferedMs: Long) = Unit
        override fun onSeekApplied() = Unit
        override fun onVideoSize(size: VideoSize?) = Unit
        override fun onBuffering(isBuffering: Boolean) = Unit
        override fun onCompleted() {
            completed++
        }
        override fun onFailed(cause: Throwable) = Unit
        override fun onFrame(frame: VideoFrame) = Unit
    }

    private class Rig(val playback: FxPlayback, val player: ScriptedNativePlayer, val sink: CountingSink) {
        fun transport(from: Int): List<String> = player.log.entries.drop(from)
            .filter { it.call == NativeCall.PLAY || it.call == NativeCall.PAUSE || it.call == NativeCall.SEEK }
            .map { if (it.arg == null) "${it.call}" else "${it.call}(${it.arg.toLong()})" }
    }

    private fun FxModelScope.ended(wedges: Boolean): Rig {
        val composed: ComposedBackend = composeAll(ScriptedBackend(host))
        val backend: NativeBackend = object : NativeBackend by composed {
            override val host: FxHost = object : FxHost by composed.host {
                override val pauseAtEndWedges: Boolean = wedges
            }
        }
        val sink = CountingSink()
        val playback: FxPlayback = runBlocking {
            val opening = async { FxPlayback.open("scripted:${TestClip.ASSET}", sink, 30, 15_000L, backend, onCreated = {}) }
            // The source is probed on a real IO thread; the queue is drained until the open has its player.
            while (!opening.isCompleted) {
                this@ended.host.runUntilIdle()
                yield()
            }
            opening.await()
        }
        advanceBy(50)
        playback.start()
        advanceBy(5_000)
        assertEquals(1, sink.completed, "the premise: the source ran to its end")
        return Rig(playback, composed.last.player, sink)
    }

    @Test
    fun theEndedPlayerIsNeverPausedNotEvenByAPause() = fxModel {
        val rig: Rig = ended(wedges = true)
        assertEquals(listOf("PLAY"), rig.transport(0), "the end of the source paused the player")
        val before: Int = rig.player.log.size
        rig.playback.pause()
        advanceBy(50)
        assertEquals(emptyList(), rig.transport(before), "a pause() at the end reached the player")
    }

    @Test
    fun theFirstSeekFromTheEndPausesThePlayer() = fxModel {
        val rig: Rig = ended(wedges = true)
        val before: Int = rig.player.log.size
        rig.playback.seekTo(1_000L)
        advanceBy(50)
        rig.playback.seekTo(2_000L)
        advanceBy(50)
        assertEquals(listOf("SEEK(1000)", "PAUSE", "SEEK(2000)"), rig.transport(before))
        val resumed: Int = rig.player.log.size
        rig.playback.start()
        advanceBy(50)
        assertEquals(listOf("PLAY"), rig.transport(resumed), "a later seek is the second one, none is given at the start")
    }

    @Test
    fun aStartAfterOneSeekFromTheEndGivesThePositionOnceMore() = fxModel {
        val rig: Rig = ended(wedges = true)
        rig.playback.seekTo(1_000L)
        advanceBy(50)
        val before: Int = rig.player.log.size
        rig.playback.start()
        advanceBy(50)
        assertEquals(listOf("SEEK(1000)", "PLAY"), rig.transport(before))
    }

    @Test
    fun aStartAtTheEndSeeksToTheStartAndPlaysAndPausesAsUsualAfterwards() = fxModel {
        val rig: Rig = ended(wedges = true)
        val before: Int = rig.player.log.size
        rig.playback.start()
        advanceBy(500)
        rig.playback.pause()
        advanceBy(50)
        assertEquals(listOf("SEEK(0)", "PLAY", "PAUSE"), rig.transport(before))
    }

    @Test
    fun elsewhereTheEndPausesThePlayerAndASeekIsOneSeek() = fxModel {
        val rig: Rig = ended(wedges = false)
        assertEquals(listOf("PLAY", "PAUSE"), rig.transport(0))
        val before: Int = rig.player.log.size
        rig.playback.seekTo(1_000L)
        advanceBy(50)
        assertEquals(listOf("SEEK(1000)"), rig.transport(before))
    }
}
