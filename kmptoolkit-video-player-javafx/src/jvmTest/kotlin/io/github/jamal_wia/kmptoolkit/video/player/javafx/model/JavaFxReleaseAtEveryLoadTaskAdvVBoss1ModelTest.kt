package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeStatus
import io.github.jamal_wia.kmptoolkit.video.player.javafx.RecordingListener
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/**
 * Unit V boss 1, lifecycle chaos on the model tier: `release()` made between every two FX tasks of a `load()` (the hook of
 * [FxModelScope.beforeEachTask] runs it between two blocks, as another thread would), followed by late native events of the
 * released player (an end of media, a stall), then a fresh `load()` on the same engine.
 *
 * Contract (`VideoPlaybackEngine` KDoc): "Never call the listener after [release], including callbacks already queued on a
 * platform thread"; "[load] honors cancellation, throws to report failure, and leaves nothing playable behind in either
 * case"; "[release] ... is idempotent and safe after a failed [load]; [load] after [release] works"; and the
 * `JavaFxVideoEngine` KDoc, "Every listener call and frame goes through the session under [lock] and is dropped once the
 * session is closed".
 */
@OptIn(ToolkitInternalApi::class)
class JavaFxReleaseAtEveryLoadTaskAdvVBoss1ModelTest {

    private class Outcome(val releasedDuringLoad: Boolean, val description: String)

    private fun FxModelScope.drive(body: suspend () -> Unit) {
        // timing-hygiene-ignore: TH2 bound the real-time hang bound of a load whose IO hop is real
        val deadline: Long = System.nanoTime() + LOAD_BOUND_MS * NANOS_PER_MILLI
        runBlocking {
            val running = async { body() }
            while (!running.isCompleted) {
                host.runUntilIdle()
                yield()
                // timing-hygiene-ignore: TH2 bound the real-time hang bound of a load whose IO hop is real
                if (!running.isCompleted && System.nanoTime() - deadline > 0L) {
                    running.cancel()
                    throw AssertionError("the load did not end within $LOAD_BOUND_MS ms of real time ($host)")
                }
                Thread.onSpinWait()
            }
            running.await()
        }
    }

    private fun runCase(releaseBeforeTask: Int): Outcome {
        var outcome = Outcome(false, "")
        fxModel {
            val backend: ComposedBackend = composeAll(ScriptedBackend(host), TimeScript())
            val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
            val listener = RecordingListener()
            engine.setListener(listener)
            var tasks = 0
            var heardBeforeRelease: Int = -1
            var playersAtRelease: Int = -1
            beforeEachTask {
                if (tasks == releaseBeforeTask && heardBeforeRelease < 0) {
                    engine.release()
                    heardBeforeRelease = listener.events.size
                    playersAtRelease = backend.players.size
                }
                tasks++
            }
            var loadResult: Result<Unit>? = null
            drive { loadResult = runCatching { engine.load(VideoSource.Asset(TestClip.ASSET)) } }
            beforeEachTask(null)
            val released: Boolean = heardBeforeRelease >= 0
            if (!released) {
                engine.release()
                heardBeforeRelease = listener.events.size
            }
            val result: Result<Unit> = requireNotNull(loadResult)
            val failure: Throwable? = result.exceptionOrNull()
            if (failure != null) {
                assertTrue(
                    failure is VideoPlayerReleasedException || failure is CancellationException,
                    "task $releaseBeforeTask: a load released meanwhile failed with $failure",
                )
            }
            // Late events of every player built so far, as JavaFX would deliver ones it had queued.
            for (composed: ComposedPlayer in backend.players) {
                val player: ScriptedNativePlayer = composed.player
                onFx {
                    player.forceStatus(NativeStatus.STALLED)
                    player.deliverEndOfMedia(ignoreClearedHandler = true)
                }
            }
            advanceBy(500)
            assertEquals(
                heardBeforeRelease,
                listener.events.size,
                "task $releaseBeforeTask: the listener heard ${listener.events.drop(heardBeforeRelease)} after release() returned",
            )
            assertEquals(0L, engine.durationMs(), "task $releaseBeforeTask: a released engine still reports a length")
            assertEquals(null, engine.frames.value, "task $releaseBeforeTask: a released engine still holds a frame")
            for ((index: Int, composed: ComposedPlayer) in backend.players.withIndex()) {
                val player: ScriptedNativePlayer = composed.player
                val disposes: Int = player.log.calls(NativeCall.DISPOSE).count { it.effective }
                assertEquals(1, disposes, "task $releaseBeforeTask: native player $index was disposed $disposes times\n${player.log}")
            }
            // Load after release works.
            val before: Int = backend.players.size
            drive { engine.load(VideoSource.Asset(TestClip.ASSET)) }
            assertTrue(engine.durationMs() > 0L, "task $releaseBeforeTask: the engine did not load again after the release")
            assertEquals(before + 1, backend.players.size, "control: the second load built its own player")
            engine.release()
            advanceBy(50)
            outcome = Outcome(released, "task $releaseBeforeTask: players at release $playersAtRelease, load ${result.exceptionOrNull() ?: "ok"}")
        }
        return outcome
    }

    @Test
    fun releaseBetweenAnyTwoFxTasksOfALoadIsFinalAndLeavesTheEngineReusable() {
        val failures: MutableList<String> = mutableListOf()
        var releasedCases = 0
        var task = 0
        while (task < MAX_TASKS) {
            val outcome: Outcome = try {
                runCase(task)
            } catch (failure: Throwable) {
                failures += failure.message?.take(MESSAGE_LIMIT) ?: failure.toString()
                Outcome(true, "failed")
            }
            if (!outcome.releasedDuringLoad) break
            releasedCases++
            task++
        }
        assertTrue(releasedCases >= 2, "control: only $releasedCases releases landed inside a load")
        assertEquals(emptyList(), failures, "${failures.size} of $releasedCases release points failed")
    }

    private companion object {
        const val MAX_TASKS: Int = 60
        const val LOAD_BOUND_MS: Long = 10_000L
        const val MESSAGE_LIMIT: Int = 1_200
        const val NANOS_PER_MILLI: Long = 1_000_000L
    }
}
