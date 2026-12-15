package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoFrame
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.FxHost
import io.github.jamal_wia.kmptoolkit.video.player.javafx.FxPlayback
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxBackend
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoPlayerException
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeBackend
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeStatus
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javafx.scene.media.MediaException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/**
 * The retry of a load that fails with a transient decoder error (`FxPlayback.open`, `NativeBackend.isTransientLoadFailure`):
 * on Windows OpenJFX gives no picture for a whole H.264 stream now and then and reports `ERROR_MEDIA_INVALID` before READY;
 * a fresh `Media` and `MediaPlayer` usually succeed. The oracle is `05-platform-notes.md`, "Windows: H.264 loads that fail at
 * random": the caller sees one load; the failed player is disposed exactly once and a fresh source is probed; a failure after
 * READY, an error the platform does not call transient, and a platform that never does, are never retried; the budget bounds
 * the retries and the last error is thrown unchanged with the attempt count suppressed into it; cancellation, release, a
 * newer load and the exit of the toolkit end the retrying and leave no player behind.
 *
 * Over the scripted players on the virtual clock: no media, no Windows needed. Every wait is on the host's virtual timers.
 */
@OptIn(ToolkitInternalApi::class)
class TransientLoadRetryModelTest {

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

    /** The backend of one test: scripted players, a scripted answer to "is it transient", and counters of what the retry did. */
    private class Rig(
        val scripted: ScriptedBackend,
        val composed: ComposedBackend,
        transient: (Throwable) -> Boolean,
    ) {
        val exited: AtomicBoolean = AtomicBoolean(false)
        val pauses: AtomicInteger = AtomicInteger(0)
        val retries: MutableList<Pair<Int, Throwable>> = CopyOnWriteArrayList()
        val probesByCreate: MutableList<Int> = CopyOnWriteArrayList()

        val backend: NativeBackend = object : NativeBackend by composed {
            override val host: FxHost = object : FxHost by composed.host {
                override fun after(delayMillis: Double, block: () -> Unit) {
                    if (delayMillis == RETRY_PAUSE_MS) pauses.incrementAndGet()
                    composed.host.after(delayMillis, block)
                }

                override fun hasExitedNow(): Boolean = exited.get()
            }

            override fun create(source: io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeSource): io.github.jamal_wia.kmptoolkit.video.player.javafx.NativePlayer {
                probesByCreate += scripted.probed.size
                return composed.create(source)
            }

            override fun isTransientLoadFailure(error: Throwable): Boolean = transient(error)
        }

        /** Every native player that was built, in order. */
        val players: List<ScriptedNativePlayer> get() = composed.players.map { it.player }

        /** How many times each player was really disposed (the first `dispose()` call only counts). */
        fun disposals(player: ScriptedNativePlayer): Int = player.log.calls(NativeCall.DISPOSE).count { it.effective }
    }

    private fun FxModelScope.rig(
        failingPlayers: Int,
        cause: Throwable = IllegalStateException("scripted transient load failure"),
        script: StatusScript = StatusScript(),
        transient: (Throwable) -> Boolean = { error: Throwable -> isOrWraps(error, cause) },
    ): Rig {
        val scripted = ScriptedBackend(host, script = script)
        scripted.failingPlayers = failingPlayers
        scripted.failingCause = cause
        return Rig(scripted, composeAll(scripted), transient)
    }

    /** Drives the host until [opening] finished, with a real-time bound against a hang. */
    private fun <T> FxModelScope.finish(opening: Deferred<T>, what: String = "open") {
        // timing-hygiene-ignore: TH2 bound the real-time hang bound of an open whose IO hop is real
        val deadline: Long = System.nanoTime() + BOUND_MS * 1_000_000L
        runBlocking {
            while (!opening.isCompleted) {
                host.runUntilIdle()
                yield()
                // timing-hygiene-ignore: TH2 bound the real-time hang bound of an open whose IO hop is real
                if (!opening.isCompleted && System.nanoTime() - deadline > 0L) {
                    opening.cancel()
                    throw AssertionError("$what did not finish within $BOUND_MS ms of real time ($host)")
                }
                Thread.onSpinWait()
            }
        }
    }

    private class Opened(val result: Result<FxPlayback>, val created: Int)

    private fun FxModelScope.open(rig: Rig, budgetMs: Long, sink: CountingSink = CountingSink(), readyTimeoutMs: Long = 15_000L): Opened {
        var created = 0
        var result: Result<FxPlayback>? = null
        runBlocking {
            val opening = async {
                runCatching {
                    FxPlayback.open(
                        "scripted:${TestClip.ASSET}", sink, 30, readyTimeoutMs, rig.backend,
                        onCreated = { created++ },
                        transientRetryBudgetMs = budgetMs,
                        onRetry = { attempt: Int, error: Throwable -> rig.retries += attempt to error },
                    )
                }
            }
            finish(opening)
            result = opening.await()
        }
        advanceBy(50)
        return Opened(checkNotNull(result), created)
    }

    private fun assertOnlyTheLastPlayerLives(rig: Rig, aliveLast: Boolean) {
        val players: List<ScriptedNativePlayer> = rig.players
        players.forEachIndexed { index: Int, player: ScriptedNativePlayer ->
            val last: Boolean = index == players.lastIndex
            if (last && aliveLast) {
                assertTrue(player.status != NativeStatus.DISPOSED, "the player that loaded was disposed")
                assertEquals(0, rig.disposals(player), "the player that loaded was disposed")
            } else {
                assertEquals(1, rig.disposals(player), "player ${index + 1} of ${players.size} was disposed ${rig.disposals(player)} times: ${player.log.tail(6)}")
            }
        }
    }

    @Test
    fun aLoadThatFailsNeverIsOneAttempt() = fxModel {
        val rig: Rig = rig(failingPlayers = 0)
        val opened: Opened = open(rig, budgetMs = 60_000L)
        assertTrue(opened.result.isSuccess, "a load that did not fail failed: ${opened.result}")
        assertEquals(1, rig.players.size)
        assertEquals(emptyList(), rig.retries)
        assertEquals(1, opened.created)
        assertOnlyTheLastPlayerLives(rig, aliveLast = true)
    }

    @Test
    fun oneTransientFailureIsOneRetryAndTheCallerSeesOneLoad() = fxModel {
        val rig: Rig = rig(failingPlayers = 1)
        val sink = CountingSink()
        val opened: Opened = open(rig, budgetMs = 60_000L, sink = sink)
        assertTrue(opened.result.isSuccess, "the retry did not make the load succeed: ${opened.result.exceptionOrNull()}")
        assertEquals(2, rig.players.size, "a fresh player was not built after the failure")
        assertEquals(2, opened.created, "onCreated must run for every player, so the caller can attach the new one")
        assertEquals(listOf(1), rig.retries.map { it.first })
        assertTrue(isOrWraps(rig.retries.single().second, rig.scripted.failingCause))
        assertEquals(listOf(1, 2), rig.probesByCreate, "the retry did not probe a fresh source: the failed Media must not be reused")
        assertEquals(emptyList(), sink.failed.toList(), "a failure that was retried reached the sink as a playback failure")
        assertOnlyTheLastPlayerLives(rig, aliveLast = true)
    }

    @Test
    fun manyTransientFailuresWithinTheBudgetAreOneLoadAndEveryFailedPlayerIsDisposedOnce() = fxModel {
        val rig: Rig = rig(failingPlayers = 7)
        val opened: Opened = open(rig, budgetMs = 600_000L)
        assertTrue(opened.result.isSuccess, "the load did not succeed within the budget: ${opened.result.exceptionOrNull()}")
        assertEquals(8, rig.players.size)
        assertEquals((1..7).toList(), rig.retries.map { it.first })
        assertOnlyTheLastPlayerLives(rig, aliveLast = true)
    }

    @Test
    fun theFirstTwoRetriesWaitNotAtAllAndEveryLaterOneFiftyMilliseconds() = fxModel {
        val two: Rig = rig(failingPlayers = 2)
        assertTrue(open(two, budgetMs = 600_000L).result.isSuccess)
        assertEquals(0, two.pauses.get(), "a pause was made before the second or the third attempt")
        val five: Rig = rig(failingPlayers = 5)
        assertTrue(open(five, budgetMs = 600_000L).result.isSuccess)
        assertEquals(3, five.pauses.get(), "the attempts 4 to 6 each follow a pause of $RETRY_PAUSE_MS ms")
    }

    @Test
    fun aSpentBudgetThrowsTheLastErrorUnchangedWithTheAttemptCount() = fxModel {
        val rig: Rig = rig(failingPlayers = 100_000)
        val opened: Opened = open(rig, budgetMs = 400L)
        val error: Throwable = checkNotNull(opened.result.exceptionOrNull()) { "an endless failure succeeded" }
        assertTrue(isOrWraps(error, rig.scripted.failingCause), "the error was replaced by $error")
        val attempts: Int = rig.players.size
        assertTrue(attempts in 3..200, "the budget of 400 ms bounded the attempts to a surprising $attempts")
        assertEquals(attempts - 1, rig.retries.size, "every attempt but the last was a retry")
        assertTrue(
            generateSequence(error) { it.cause }.any { link: Throwable ->
                link.suppressed.any { it.message.orEmpty().contains("$attempts attempts") }
            },
            "the attempt count $attempts is not suppressed into the error or a link of its cause chain: ${generateSequence(error) { it.cause }.map { "${it.javaClass.simpleName}[${it.suppressed.toList()}]" }.toList()}",
        )
        assertOnlyTheLastPlayerLives(rig, aliveLast = false)
    }

    @Test
    fun aBudgetOfZeroTurnsTheRetryOff() = fxModel {
        val rig: Rig = rig(failingPlayers = 1)
        val opened: Opened = open(rig, budgetMs = 0L)
        assertTrue(isOrWraps(opened.result.exceptionOrNull(), rig.scripted.failingCause), "the error was replaced by ${opened.result.exceptionOrNull()}")
        assertEquals(1, rig.players.size)
        assertEquals(emptyList(), rig.retries)
        assertEquals(
            emptyList(),
            generateSequence(opened.result.exceptionOrNull()) { it.cause }.flatMap { it.suppressed.asSequence() }.toList(),
            "one attempt has no count to report",
        )
    }

    @Test
    fun anErrorThePlatformDoesNotCallTransientIsNotRetried() = fxModel {
        val cause = IllegalStateException("not transient")
        val rig: Rig = rig(failingPlayers = 5, cause = cause, transient = { false })
        val opened: Opened = open(rig, budgetMs = 60_000L)
        assertTrue(isOrWraps(opened.result.exceptionOrNull(), cause), "the error was replaced by ${opened.result.exceptionOrNull()}")
        assertEquals(1, rig.players.size, "a failure that is not transient was retried")
        assertEquals(emptyList(), rig.retries)
        assertOnlyTheLastPlayerLives(rig, aliveLast = false)
    }

    @Test
    fun aBackendThatNeverCallsAnErrorTransientNeverRetries() = fxModel {
        // The default of NativeBackend, which is what macOS and Linux get.
        val scripted = ScriptedBackend(host)
        scripted.failingPlayers = 5
        val composed: ComposedBackend = composeAll(scripted)
        val rig = Rig(scripted, composed) { error: Throwable -> composed.isTransientLoadFailure(error) }
        val opened: Opened = open(rig, budgetMs = 60_000L)
        assertTrue(opened.result.isFailure)
        assertEquals(1, rig.players.size, "a platform that never calls an error transient retried")
    }

    @Test
    fun aFailureAfterReadyIsNeverRetried() = fxModel {
        val cause = IllegalStateException("after ready")
        val rig: Rig = rig(failingPlayers = 0, script = StatusScript().failAt(500.0, cause, FailureVia.PLAYER), transient = { true })
        val sink = CountingSink()
        val opened: Opened = open(rig, budgetMs = 60_000L, sink = sink)
        assertTrue(opened.result.isSuccess, "the load failed: ${opened.result.exceptionOrNull()}")
        advanceBy(2_000)
        assertEquals(listOf<Throwable>(cause), sink.failed.toList(), "a failure after READY must reach the sink once")
        assertEquals(1, rig.players.size, "a failure after READY was retried")
        assertEquals(emptyList(), rig.retries)
    }

    @Test
    fun cancellingTheLoadDuringAnAttemptDisposesThePlayerAndBuildsNoMore() = fxModel {
        val rig: Rig = rig(failingPlayers = 100_000)
        runBlocking {
            val opening = async {
                runCatching {
                    FxPlayback.open("scripted:${TestClip.ASSET}", CountingSink(), 30, 15_000L, rig.backend, onCreated = {}, transientRetryBudgetMs = 600_000L)
                }
            }
            // Until the first player exists and is still failing in its 5 ms.
            // timing-hygiene-ignore: TH2 bound the real-time hang bound of an open whose IO hop is real
            val deadline: Long = System.nanoTime() + BOUND_MS * 1_000_000L
            while (rig.players.isEmpty()) {
                host.step()
                yield()
                // timing-hygiene-ignore: TH2 bound the real-time hang bound of an open whose IO hop is real
                if (System.nanoTime() - deadline > 0L) throw AssertionError("no player was built ($host)")
                Thread.onSpinWait()
            }
            opening.cancel()
            finish(opening, "the cancelled open")
        }
        advanceBy(1_000)
        val built: Int = rig.players.size
        advanceBy(5_000)
        assertEquals(built, rig.players.size, "a player was built after the load was cancelled")
        rig.players.forEachIndexed { index: Int, player: ScriptedNativePlayer ->
            assertEquals(1, rig.disposals(player), "player ${index + 1} was disposed ${rig.disposals(player)} times")
        }
    }

    @Test
    fun cancellingTheLoadDuringThePauseBuildsNoMoreAndLeavesNoPlayer() = fxModel {
        val rig: Rig = rig(failingPlayers = 100_000)
        runBlocking {
            val opening = async {
                runCatching {
                    FxPlayback.open("scripted:${TestClip.ASSET}", CountingSink(), 30, 15_000L, rig.backend, onCreated = {}, transientRetryBudgetMs = 600_000L)
                }
            }
            // timing-hygiene-ignore: TH2 bound the real-time hang bound of an open whose IO hop is real
            val deadline: Long = System.nanoTime() + BOUND_MS * 1_000_000L
            // The pause before the fourth attempt has started: three players, the third already disposed, its timer pending.
            while (rig.pauses.get() == 0) {
                host.step()
                yield()
                // timing-hygiene-ignore: TH2 bound the real-time hang bound of an open whose IO hop is real
                if (System.nanoTime() - deadline > 0L) throw AssertionError("the pause never started ($host)")
                Thread.onSpinWait()
            }
            assertEquals(3, rig.players.size, "the pause came at the wrong attempt")
            opening.cancel()
            finish(opening, "the cancelled open")
        }
        advanceBy(5_000)
        assertEquals(3, rig.players.size, "a player was built after the load was cancelled during the pause")
        rig.players.forEachIndexed { index: Int, player: ScriptedNativePlayer ->
            assertEquals(1, rig.disposals(player), "player ${index + 1} was disposed ${rig.disposals(player)} times")
        }
    }

    @Test
    fun theToolkitExitingDuringTheRetryEndsTheLoadAtOnceAndLeavesNoPlayer() = fxModel {
        val rig: Rig = rig(failingPlayers = 100_000)
        var result: Result<FxPlayback>? = null
        runBlocking {
            val opening = async {
                runCatching {
                    FxPlayback.open("scripted:${TestClip.ASSET}", CountingSink(), 30, 600_000L, rig.backend, onCreated = {}, transientRetryBudgetMs = 600_000L)
                }
            }
            // timing-hygiene-ignore: TH2 bound the real-time hang bound of an open whose IO hop is real
            val deadline: Long = System.nanoTime() + BOUND_MS * 1_000_000L
            while (rig.players.size < 3) {
                host.step()
                yield()
                // timing-hygiene-ignore: TH2 bound the real-time hang bound of an open whose IO hop is real
                if (System.nanoTime() - deadline > 0L) throw AssertionError("no third attempt ($host)")
                Thread.onSpinWait()
            }
            rig.exited.set(true)
            finish(opening, "the open after the exit")
            result = opening.await()
        }
        advanceBy(1_000)
        val error: Throwable? = result?.exceptionOrNull()
        assertTrue(error is JavaFxVideoPlayerException.RuntimeUnavailable, "the exit during the retry was reported as $error")
        rig.players.forEachIndexed { index: Int, player: ScriptedNativePlayer ->
            assertEquals(1, rig.disposals(player), "player ${index + 1} was disposed ${rig.disposals(player)} times")
        }
    }

    @Test
    fun theWholeRetryStaysWithinTheReadyTimeout() = fxModel {
        val rig: Rig = rig(failingPlayers = 100_000)
        val opened: Opened = open(rig, budgetMs = 600_000L, readyTimeoutMs = 300L)
        val error: Throwable? = opened.result.exceptionOrNull()
        // The ready timeout runs on the real clock of the coroutine, so only the kind of the end is asserted here.
        assertTrue(
            error is JavaFxVideoPlayerException.LoadTimedOut || isOrWraps(error, rig.scripted.failingCause),
            "an endless failure ended as $error",
        )
        rig.players.forEachIndexed { index: Int, player: ScriptedNativePlayer ->
            assertEquals(1, rig.disposals(player), "player ${index + 1} was disposed ${rig.disposals(player)} times")
        }
    }

    // The engine over the retry: settings given before READY, release and a newer load during a retry.

    private fun FxModelScope.engineOf(rig: Rig, budgetMs: Long = 600_000L): JavaFxVideoEngine =
        JavaFxVideoEngine(runtime = {}, backend = { rig.backend }, transientRetryBudgetMs = budgetMs)

    @Test
    fun settingsGivenBeforeTheLoadArriveAtThePlayerThatLoaded() = fxModel {
        val rig: Rig = rig(failingPlayers = 3)
        val engine: JavaFxVideoEngine = engineOf(rig)
        engine.setSpeed(2f)
        engine.setVolume(0.25f)
        engine.setLooping(true)
        load(engine, VideoSource.Asset(TestClip.ASSET))
        advanceBy(100)
        assertEquals(4, rig.players.size)
        val loaded: ScriptedNativePlayer = rig.players.last()
        assertEquals(2.0, loaded.rate, 1e-9, "the speed given before the load did not reach the player that loaded")
        assertEquals(0.25, loaded.volume, 1e-9, "the volume given before the load did not reach the player that loaded")
        assertEquals(-1, loaded.cycleCount, "looping given before the load did not reach the player that loaded")
        engine.release()
        advanceBy(50)
        assertOnlyTheLastPlayerLivesAfterRelease(rig)
    }

    private fun assertOnlyTheLastPlayerLivesAfterRelease(rig: Rig) {
        rig.players.forEachIndexed { index: Int, player: ScriptedNativePlayer ->
            assertEquals(1, rig.disposals(player), "player ${index + 1} was disposed ${rig.disposals(player)} times")
        }
    }

    @Test
    fun releasingTheEngineDuringTheRetryEndsTheLoadAsReleasedAndLeavesNoPlayer() = fxModel {
        val rig: Rig = rig(failingPlayers = 100_000)
        val engine: JavaFxVideoEngine = engineOf(rig)
        var error: Throwable? = null
        runBlocking {
            val loading = async { runCatching { engine.load(VideoSource.Asset(TestClip.ASSET)) } }
            // timing-hygiene-ignore: TH2 bound the real-time hang bound of a load whose IO hop is real
            val deadline: Long = System.nanoTime() + BOUND_MS * 1_000_000L
            while (rig.players.size < 3) {
                host.step()
                yield()
                // timing-hygiene-ignore: TH2 bound the real-time hang bound of a load whose IO hop is real
                if (System.nanoTime() - deadline > 0L) throw AssertionError("no third attempt ($host)")
                Thread.onSpinWait()
            }
            engine.release()
            finish(loading, "the load after the release")
            error = loading.await().exceptionOrNull()
        }
        advanceBy(1_000)
        assertTrue(error is VideoPlayerReleasedException, "a release during the retry ended the load as $error")
        assertOnlyTheLastPlayerLivesAfterRelease(rig)
    }

    @Test
    fun aNewerLoadReplacesTheRetryingOneAndOnlyItsPlayerLives() = fxModel {
        val rig: Rig = rig(failingPlayers = 100_000)
        rig.scripted.failingUriContains = TestClip.ASSET
        val engine: JavaFxVideoEngine = engineOf(rig)
        var first: Throwable? = null
        runBlocking {
            val loading = async { runCatching { engine.load(VideoSource.Asset(TestClip.ASSET)) } }
            // timing-hygiene-ignore: TH2 bound the real-time hang bound of a load whose IO hop is real
            val deadline: Long = System.nanoTime() + BOUND_MS * 1_000_000L
            while (rig.players.size < 3) {
                host.step()
                yield()
                // timing-hygiene-ignore: TH2 bound the real-time hang bound of a load whose IO hop is real
                if (System.nanoTime() - deadline > 0L) throw AssertionError("no third attempt ($host)")
                Thread.onSpinWait()
            }
            // The newer load is of another file, whose players never fail: no setting is flipped while the older load is still
            // building its next player (flipping one let that player succeed and end the older load as a success, one run in
            // many on the Windows PC).
            val second = async { runCatching { engine.load(VideoSource.Asset(TestClip.AUDIO_ASSET)) } }
            finish(second, "the newer load")
            assertTrue(second.await().isSuccess, "the newer load failed: ${second.await().exceptionOrNull()}")
            finish(loading, "the replaced load")
            first = loading.await().exceptionOrNull()
        }
        advanceBy(1_000)
        assertTrue(first is VideoPlayerReleasedException, "the replaced load ended as $first")
        val alive: List<ScriptedNativePlayer> = rig.players.filter { rig.disposals(it) == 0 }
        assertEquals(1, alive.size, "players alive after the newer load: ${alive.size} of ${rig.players.size}")
        engine.release()
        advanceBy(50)
        assertOnlyTheLastPlayerLivesAfterRelease(rig)
    }

    // The real backend's answer, on whatever machine this runs.

    @Test
    fun theJavaFxBackendCallsOnlyTheDecoderErrorOfWindowsTransient() {
        val windows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")
        val decoder = mediaException(MediaException.Type.UNKNOWN, "[GSTMediaPlayer@1] ERROR_MEDIA_INVALID: ERROR_MEDIA_INVALID")
        assertEquals(windows, JavaFxBackend.isTransientLoadFailure(decoder), "the decoder error is transient on Windows only")
        assertEquals(windows, JavaFxBackend.isTransientLoadFailure(IllegalStateException("outer", decoder)), "a copy wrapped around it is the same failure")
        assertFalse(JavaFxBackend.isTransientLoadFailure(mediaException(MediaException.Type.MEDIA_UNSUPPORTED, "ERROR_MEDIA_UNSUPPORTED")), "another media error is not transient")
        assertFalse(JavaFxBackend.isTransientLoadFailure(mediaException(MediaException.Type.MEDIA_INACCESSIBLE, "file missing")))
        assertFalse(JavaFxBackend.isTransientLoadFailure(IllegalStateException("ERROR_MEDIA_INVALID")), "only a MediaException is")
    }

    /** The constructor of `MediaException` is package-private; OpenJFX is on the plain classpath here, so reflection reaches it. */
    private fun mediaException(type: MediaException.Type, message: String): MediaException =
        MediaException::class.java.getDeclaredConstructor(MediaException.Type::class.java, String::class.java)
            .apply { isAccessible = true }
            .newInstance(type, message)

    /**
     * Whether [error] is [original] or a copy of it that points at it: a coroutine may hand over a copy of an exception it
     * rethrows (stack trace recovery), with the original as its cause.
     */
    private fun isOrWraps(error: Throwable?, original: Throwable): Boolean =
        generateSequence(error) { it.cause }.any { it === original }

    private companion object {
        const val BOUND_MS: Long = 20_000L
        const val RETRY_PAUSE_MS: Double = 50.0
    }
}
