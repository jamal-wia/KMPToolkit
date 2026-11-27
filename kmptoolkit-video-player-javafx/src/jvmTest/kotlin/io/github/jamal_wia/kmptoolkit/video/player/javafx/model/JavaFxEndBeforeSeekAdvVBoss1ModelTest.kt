package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerState
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/**
 * Unit V boss 1: a seek away from the end made just as the source reaches its end, through the shared player over the real
 * `JavaFxVideoEngine` and `FxPlayback` (model tier, virtual time, one thread).
 *
 * Contract: docs/kmptoolkit-video-player/04-api-reference.md, "A completion the platform reported before a seek away from the
 * end ... is dropped as stale ... When the player drops a completion as stale while it is `Playing`, it calls
 * `VideoPlaybackEngine.start()` and `setSpeed` again, so a seek made just as the source reached its end wins"; the
 * `VideoPlaybackEngine` KDoc, "A completion describes the playhead when it was reported: one reported while a seek away from the
 * end is being applied is dropped as stale".
 *
 * The existing twins (`SeekFamilyModelTest.aSeekQueuedRightBehindTheEndOfMediaStillResumesAtTheTarget` and
 * `aSeekThatRunsBeforeAnEndOfMediaRaisedEarlierStillResumesAtTheTarget`) build exactly these two orders but assert only the
 * engine's playhead and the absence of a restart seek; these tests assert what the consumer sees: the player's state, and
 * that playback goes on from the target. The seek is made from outside the FX thread (the shared player is driven from the
 * app's thread, never the FX thread, on a desktop), so it is posted behind whatever the FX thread already has queued.
 */
class JavaFxEndBeforeSeekAdvVBoss1ModelTest {

    private class Rig(val engine: JavaFxVideoEngine, val backend: ComposedBackend, val player: VideoPlayer) {
        val composed: ComposedPlayer get() = backend.last
        val native: ScriptedNativePlayer get() = composed.player
        val time: TimeModel get() = composed.time
    }

    private fun FxModelScope.playerRig(body: Rig.() -> Unit) {
        val backend: ComposedBackend = composeAll(ScriptedBackend(host), TimeScript())
        val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
        val player: VideoPlayer = videoPlayer(engine)
        prepare(player, VideoSource.Asset(TestClip.ASSET))
        try {
            Rig(engine, backend, player).body()
        } finally {
            player.release()
            advanceBy(50)
        }
    }

    private fun FxModelScope.prepare(player: VideoPlayer, source: VideoSource) {
        // timing-hygiene-ignore: TH2 bound the real-time hang bound of a prepare whose IO hop is real
        val deadline: Long = System.nanoTime() + PREPARE_BOUND_MS * NANOS_PER_MILLI_LONG
        runBlocking {
            val preparing = async { player.prepare(source) }
            while (!preparing.isCompleted) {
                host.runUntilIdle()
                yield()
                // timing-hygiene-ignore: TH2 bound the real-time hang bound of a prepare whose IO hop is real
                if (!preparing.isCompleted && System.nanoTime() - deadline > 0L) {
                    preparing.cancel()
                    throw AssertionError("prepare did not finish within $PREPARE_BOUND_MS ms of real time ($host)")
                }
                Thread.onSpinWait()
            }
            preparing.await()
        }
    }

    private fun FxModelScope.nowMs(): Double = host.elapsedNanos / NANOS_PER_MILLI

    /** After the race: the player must be Playing near the target, and the playhead must move on from there. */
    private fun FxModelScope.assertTheSeekWon(rig: Rig, what: String) {
        advanceBy(SETTLE_MS)
        val position: Long = rig.engine.positionMs()
        // Control: the engine itself honoured the seek (what the existing twins pin), so a red below is about the player state.
        assertTrue(position >= TARGET_MS - 200L, "control ($what): the engine reads $position after a seek to $TARGET_MS\n${rig.native.log}")
        val state: VideoPlayerState = rig.player.stateFlow.value
        assertTrue(
            state is VideoPlayerState.Playing,
            "$what: a seek to $TARGET_MS made as the source reached its end must win (Playing at the target), " +
                "but the player reads $state while the engine stands at $position\n${rig.native.log.tail()}",
        )
        advanceBy(MOVE_MS)
        val later: Long = rig.engine.positionMs()
        assertTrue(later > position, "$what: playback did not go on from the target ($position, then $later)\n${rig.native.log.tail()}")
    }

    /** The end is raised first (its handler is queued on the FX thread) and the app's seek is posted right behind it. */
    @Ignore("pre-existing in the JavaFX engine, not yet fixed: an end of media already queued on the FX thread wins over a seek or stop made around it")
    @Test
    fun aSeekPostedRightBehindTheEndOfMediaLeavesThePlayerPlayingAtTheTarget() = fxModel {
        playerRig {
            player.seekTo(NEAR_END_MS)
            player.play()
            var seekAt: Double = -1.0
            beforeEachTask {
                if (seekAt < 0.0 && time.endsReached == 1) {
                    seekAt = nowMs()
                    player.seekTo(TARGET_MS)
                }
            }
            var waited = 0L
            while (seekAt < 0.0 && waited < END_BOUND_MS) {
                advanceBy(10)
                waited += 10
            }
            beforeEachTask(null)
            assertTrue(seekAt >= 0.0, "control: the source never reached its end\n${native.log}")
            assertTheSeekWon(this, "end queued, seek behind it")
        }
    }

    /**
     * The other order: the app's seek runs on the FX thread first, and the end the native player had raised before it is
     * delivered right after it (the FX thread was busy, [busyMs] of virtual time).
     */
    @Ignore("pre-existing in the JavaFX engine, not yet fixed: an end of media already queued on the FX thread wins over a seek or stop made around it")
    @Test
    fun aSeekThatRunsBeforeAnEarlierEndOfMediaLeavesThePlayerPlayingAtTheTarget() {
        val failures: MutableList<String> = mutableListOf()
        for (busyMs: Long in listOf(0L, 100L, 200L)) {
            try {
                fxModel {
                    playerRig {
                        player.seekTo(NEAR_END_MS)
                        player.play()
                        advanceBy(800L)
                        assertEquals(0, time.endsReached, "premise: the end has not been reached yet")
                        player.seekTo(TARGET_MS)
                        host.postLater { native.deliverEndOfMedia() }
                        advanceBy(busyMs)
                        assertTheSeekWon(this, "seek first, earlier end delivered behind it, busy $busyMs ms")
                    }
                }
            } catch (failure: Throwable) {
                failures += failure.message?.take(MESSAGE_LIMIT) ?: failure.toString()
            }
        }
        assertEquals(emptyList(), failures, "${failures.size} of 3 cases failed")
    }

    /**
     * The same race with `stop()`, which the sentence names next to the seek ("A completion the platform reported before a
     * seek away from the end (or a `stop()` ...) is dropped as stale"): the end is raised first, the app's `stop()` is posted
     * right behind it. The player must end `Ready` at 0, as `stop()` promises, not `Completed`.
     */
    @Ignore("pre-existing in the JavaFX engine, not yet fixed: an end of media already queued on the FX thread wins over a seek or stop made around it")
    @Test
    fun aStopPostedRightBehindTheEndOfMediaLeavesThePlayerStopped() = fxModel {
        playerRig {
            player.seekTo(NEAR_END_MS)
            player.play()
            var stopAt: Double = -1.0
            beforeEachTask {
                if (stopAt < 0.0 && time.endsReached == 1) {
                    stopAt = nowMs()
                    player.stop()
                }
            }
            var waited = 0L
            while (stopAt < 0.0 && waited < END_BOUND_MS) {
                advanceBy(10)
                waited += 10
            }
            beforeEachTask(null)
            assertTrue(stopAt >= 0.0, "control: the source never reached its end\n${native.log}")
            advanceBy(SETTLE_MS)
            val position: Long = engine.positionMs()
            assertTrue(position <= 200L, "control: the engine reads $position after stop()\n${native.log}")
            val state: VideoPlayerState = player.stateFlow.value
            assertTrue(
                state is VideoPlayerState.Ready,
                "a stop() made as the source reached its end must win (Ready at 0), but the player reads $state " +
                    "while the engine stands at $position\n${native.log.tail()}",
            )
        }
    }

    private companion object {
        const val NEAR_END_MS: Long = 2_000L
        const val TARGET_MS: Long = 1_000L
        const val END_BOUND_MS: Long = 3_000L
        const val SETTLE_MS: Long = 600L
        const val MOVE_MS: Long = 300L
        const val MESSAGE_LIMIT: Int = 1_500
        const val PREPARE_BOUND_MS: Long = 10_000L
        const val NANOS_PER_MILLI: Double = 1_000_000.0
        const val NANOS_PER_MILLI_LONG: Long = 1_000_000L
    }
}
