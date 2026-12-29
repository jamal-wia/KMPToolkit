package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoFrame
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.javafx.FxPlayback
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/**
 * A source that cannot be opened (a refused connection) is reported twice by OpenJFX, in no fixed order: by the media with
 * its specific error and by the player with the generic "Could not create player!". The load must fail with the specific
 * one whichever comes first (one load in twenty gave the generic one first in a bare-player probe on Windows), and a
 * generic one that has no specific one behind it must still fail the load.
 */
@OptIn(ToolkitInternalApi::class)
class BareCreateFailureModelTest {

    private class CountingSink : FxPlayback.Sink {
        val failed: MutableList<Throwable> = CopyOnWriteArrayList()
        override fun onTimes(durationMs: Long, positionMs: Long, bufferedMs: Long) = Unit
        override fun onSeekApplied() = Unit
        override fun onVideoSize(size: VideoSize?) = Unit
        override fun onBuffering(isBuffering: Boolean) = Unit
        override fun onCompleted() = Unit
        override fun onFailed(cause: Throwable) {
            failed += cause
        }
        override fun onFrame(frame: VideoFrame) = Unit
    }

    private val bare: Throwable = ScriptedBareCreateFailure()
    private val specific: Throwable = IllegalStateException("scripted MEDIA_INACCESSIBLE")

    /**
     * Opens a clip whose script is [script]; returns what the load threw, and how much virtual time passed from the
     * moment the player was built. Not from the start of the open: its probe runs on a real IO thread, and the clock
     * this loop advances meanwhile says how busy the machine is, not how long the load waited.
     */
    private fun FxModelScope.openFailing(script: StatusScript, sink: CountingSink = CountingSink()): Pair<Throwable?, Long> {
        val backend: ComposedBackend = composeAll(ScriptedBackend(host, script = script))
        // timing-hygiene-ignore: TH2 bound the real-time hang bound of an open whose IO hop is real
        val deadline: Long = System.nanoTime() + BOUND_MS * 1_000_000L
        var builtAtNanos = 0L
        var elapsedMs = 0L
        val thrown: Throwable? = runBlocking {
            val opening = async { runCatching { FxPlayback.open("scripted:${TestClip.ASSET}", sink, 30, READY_TIMEOUT_MS, backend, onCreated = { builtAtNanos = host.nanoTime() }) } }
            while (!opening.isCompleted) {
                host.runUntilIdle()
                advanceBy(1)
                yield()
                // timing-hygiene-ignore: TH2 bound the real-time hang bound of an open whose IO hop is real
                if (!opening.isCompleted && System.nanoTime() - deadline > 0L) {
                    opening.cancel()
                    throw AssertionError("open did not finish within $BOUND_MS ms of real time ($host)")
                }
                Thread.onSpinWait()
            }
            elapsedMs = (host.nanoTime() - builtAtNanos) / 1_000_000L
            opening.await().exceptionOrNull()
        }
        advanceBy(50)
        assertEquals(emptyList(), sink.failed.toList(), "a failure that failed the load reached the sink")
        return thrown to elapsedMs
    }

    private fun assertFailedWith(expected: Throwable, thrown: Throwable?) {
        // Coroutines may hand over a copy of the exception (stack trace recovery): compare the type and the message.
        assertEquals(
            "${expected.javaClass.name}: ${expected.message}",
            thrown?.let { "${it.javaClass.name}: ${it.message}" },
            "the load failed with $thrown",
        )
    }

    @Test
    fun theSpecificMediaErrorWinsWhenThePlayersGenericOneComesFirst() = fxModel {
        val (thrown, _) = openFailing(StatusScript().failAt(5.0, bare, FailureVia.PLAYER).failAt(20.0, specific, FailureVia.MEDIA))
        assertFailedWith(specific, thrown)
    }

    @Test
    fun theSpecificMediaErrorWinsWhenItComesFirst() = fxModel {
        val (thrown, _) = openFailing(StatusScript().failAt(5.0, specific, FailureVia.MEDIA).failAt(20.0, bare, FailureVia.PLAYER))
        assertFailedWith(specific, thrown)
    }

    @Test
    fun theSpecificMediaErrorWinsWhenTheMediaHoldsItButHasNotReportedIt() = fxModel {
        val (thrown, _) = openFailing(
            StatusScript().failAt(5.0, specific, FailureVia.MEDIA_UNREPORTED).failAt(20.0, bare, FailureVia.PLAYER),
        )
        assertFailedWith(specific, thrown)
    }

    @Test
    fun aGenericErrorWithNothingBehindItStillFailsTheLoadWithItself() = fxModel {
        val (thrown, elapsed) = openFailing(StatusScript().failAt(5.0, bare, FailureVia.PLAYER))
        assertFailedWith(bare, thrown)
        assertTrue(elapsed < READY_TIMEOUT_MS, "the load waited for the ready timeout ($elapsed ms) instead of failing after the short grace")
    }

    @Test
    fun aSpecificErrorAfterTheGraceIsTooLate() = fxModel {
        val (thrown, _) = openFailing(StatusScript().failAt(5.0, bare, FailureVia.PLAYER).failAt(2_000.0, specific, FailureVia.MEDIA))
        assertFailedWith(bare, thrown)
    }

    @Test
    fun anOrdinaryPlayerErrorIsNotHeldBack() = fxModel {
        val ordinary: Throwable = IllegalStateException("scripted ordinary player error")
        val (thrown, elapsed) = openFailing(StatusScript().failAt(5.0, ordinary, FailureVia.PLAYER).failAt(20.0, specific, FailureVia.MEDIA))
        assertSame(ordinary.javaClass, thrown?.javaClass)
        assertFailedWith(ordinary, thrown)
        assertTrue(elapsed < 100, "an ordinary failure waited $elapsed ms")
    }

    private companion object {
        const val BOUND_MS: Long = 10_000L
        const val READY_TIMEOUT_MS: Long = 5_000L
    }
}
