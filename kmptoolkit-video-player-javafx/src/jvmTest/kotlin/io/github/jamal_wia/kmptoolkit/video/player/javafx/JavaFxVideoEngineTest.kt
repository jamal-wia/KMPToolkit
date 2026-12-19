package io.github.jamal_wia.kmptoolkit.video.player.javafx

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoFrame
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javafx.application.Platform
import javafx.scene.media.MediaException
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The engine against real JavaFX Media and a real clip, per the [VideoPlaybackEngine] contract.
 * Skipped where the toolkit cannot start (see [assumeJavaFxMedia]).
 */
@OptIn(ToolkitInternalApi::class)
class JavaFxVideoEngineTest {

    private lateinit var engine: JavaFxVideoEngine
    private lateinit var listener: RecordingListener

    @BeforeTest
    fun setUp() {
        assumeJavaFxMedia()
        engine = realMediaEngine()
        listener = RecordingListener()
        engine.setListener(listener)
    }

    @AfterTest
    fun tearDown() {
        if (::engine.isInitialized) engine.release()
    }

    private fun load(source: VideoSource = VideoSource.Asset(TestClip.ASSET)) = runBlocking {
        withTimeout(LOAD_TIMEOUT_MS) { engine.load(source) }
    }

    private fun awaitFrame(predicate: (VideoFrame) -> Boolean = { true }): VideoFrame {
        var match: VideoFrame? = null
        awaitTrue(message = { "no matching frame; last = ${engine.frames.value?.describe()}" }) {
            match = engine.frames.value?.takeIf(predicate)
            match != null
        }
        return match!!
    }

    @Test
    fun loadingAnAssetReportsDurationAndPictureSize() {
        assumeRealVideo()
        load()

        assertTrue(abs(engine.durationMs() - TestClip.DURATION_MS) <= 100L, "duration ${engine.durationMs()}")
        awaitTrue(message = { "size events: ${listener.events}" }) {
            EngineEvent.Size(VideoSize(TestClip.WIDTH, TestClip.HEIGHT)) in listener.events
        }
        assertTrue(listener.events.none { it is EngineEvent.Failed }, "${listener.events}")
    }

    @Test
    fun loadingAFileWorksLikeAnAsset() {
        assumeRealVideo()
        load(VideoSource.File(TestClip.copyToTempFile().absolutePath))
        assertTrue(abs(engine.durationMs() - TestClip.DURATION_MS) <= 100L, "duration ${engine.durationMs()}")
    }

    @Test
    fun aFileThatIsNotVideoFailsToLoadAndLeavesNothingBehind() {
        val garbage: File = File.createTempFile("kmptoolkit-garbage", ".mp4").apply {
            deleteOnExit()
            writeBytes(ByteArray(4_096) { (it * 31).toByte() })
        }
        // JavaFX either rejects it (GStreamer on Linux/Windows) or never answers (AVFoundation on
        // macOS), which the engine turns into LoadTimedOut. Both are failures; a hang is not.
        engine = JavaFxVideoEngine(readyTimeoutMs = 3_000L).also { it.setListener(listener) }
        val error: Throwable = assertFails { load(VideoSource.File(garbage.absolutePath)) }
        assertTrue(
            error is JavaFxVideoPlayerException.LoadTimedOut || error is MediaException,
            "unexpected $error",
        )

        assertEquals(0L, engine.durationMs())
        assertEquals(0L, engine.positionMs())
        assertNull(engine.frames.value)
        engine.start() // tolerated, not playing anything
        assertTrue(listener.events.none { it is EngineEvent.Completed })
    }

    @Test
    fun anUnreachableRemoteFailsToLoad() {
        // Nothing listens on port 1: the connection is refused at once, no network needed.
        assertFailsWith<MediaException> { load(VideoSource.Remote("http://127.0.0.1:1/clip.mp4")) }
        assertEquals(0L, engine.durationMs())
    }

    @Test
    fun framesHaveThePictureSizeAndItsContent() {
        assumeRealVideo()
        load()
        engine.start()

        val frame: VideoFrame = awaitFrame()
        assertEquals(TestClip.WIDTH, frame.width)
        assertEquals(TestClip.HEIGHT, frame.height)
        assertEquals(TestClip.WIDTH * TestClip.HEIGHT, frame.pixels.size)
        // The clip is solid red: the centre pixel is red, not a black or white placeholder.
        val argb: Int = frame.pixels[(TestClip.HEIGHT / 2) * TestClip.WIDTH + TestClip.WIDTH / 2]
        val red: Int = (argb shr 16) and 0xFF
        val green: Int = (argb shr 8) and 0xFF
        val blue: Int = argb and 0xFF
        assertTrue(red > 180 && green < 80 && blue < 80, "centre pixel #${Integer.toHexString(argb)}")
    }

    @Test
    fun aFrameIsProducedWithoutPlaying() {
        assumeRealVideo()
        load()
        // Loaded but never started: a surface should still show the first picture.
        awaitFrame { it.width == TestClip.WIDTH }
    }

    @Test
    fun playingAdvancesThePositionAndPauseHoldsIt() {
        assumeRealVideo()
        load()
        engine.start()
        awaitTrue(message = { "position ${engine.positionMs()}" }) { engine.positionMs() >= 500L }

        engine.pause()
        Thread.sleep(200L) // let the pause land on the FX thread
        val held: Long = engine.positionMs()
        Thread.sleep(500L)
        assertTrue(abs(engine.positionMs() - held) <= 50L, "moved from $held to ${engine.positionMs()}")
    }

    @Test
    fun seekMovesThePlayheadWhilePaused() {
        assumeRealVideo()
        load()
        engine.seekTo(1_500L)
        awaitTrue(message = { "position ${engine.positionMs()}" }) { engine.positionMs() in 1_400L..1_700L }
        Thread.sleep(300L)
        assertTrue(engine.positionMs() in 1_400L..1_700L, "position ${engine.positionMs()}")
    }

    @Test
    fun playingToTheEndCompletesOnce() {
        assumeRealVideo()
        load()
        engine.seekTo(2_600L)
        engine.start()
        awaitTrue(message = { "events ${listener.events}" }) { EngineEvent.Completed in listener.events }
        Thread.sleep(300L)
        assertEquals(1, listener.events.count { it == EngineEvent.Completed })
    }

    @Test
    fun startAfterCompletionPlaysFromTheBeginning() {
        assumeRealVideo()
        load()
        engine.seekTo(2_700L)
        engine.start()
        awaitTrue(message = { "events ${listener.events}" }) { EngineEvent.Completed in listener.events }

        engine.start()
        awaitTrue(message = { "position ${engine.positionMs()}" }) { engine.positionMs() in 1L..1_000L }
    }

    @Test
    fun seekAfterCompletionStaysPaused() {
        assumeRealVideo()
        load()
        engine.seekTo(2_600L)
        engine.start()
        awaitTrue(message = { "events ${listener.events}" }) { EngineEvent.Completed in listener.events }

        // JavaFX itself leaves its status at PLAYING here; on a backend that honours it, the seek
        // below would resume playback. The engine must have paused it - except on Windows, where a pause here breaks
        // the player (FxHost.pauseAtEndWedges) and the engine pauses at the seek instead.
        if (!JavaFxHost.pauseAtEndWedges) {
            awaitTrue(message = { "status ${inspect().status}" }) { inspect().status == "PAUSED" }
        }

        // The player reports Paused after this seek; the engine must not quietly play on from here.
        engine.seekTo(1_000L)
        awaitTrue(message = { "position ${engine.positionMs()}" }) { engine.positionMs() in 900L..1_100L }
        Thread.sleep(700L)
        assertTrue(engine.positionMs() in 900L..1_100L, "moved on to ${engine.positionMs()}")
        assertEquals("PAUSED", inspect().status)
        assertEquals(1, listener.events.count { it == EngineEvent.Completed }, "${listener.events}")

        // And start() resumes from the seek target, not from the beginning.
        engine.start()
        awaitTrue(message = { "position ${engine.positionMs()}" }) { engine.positionMs() >= 1_300L }
    }

    @Test
    fun loopingRestartsWithoutCompleting() {
        assumeRealVideo()
        load()
        engine.setLooping(true)
        engine.seekTo(2_500L)
        engine.start()
        // Past the end once: the playhead wraps around to the start.
        awaitTrue(timeoutMs = 6_000L, message = { "position ${engine.positionMs()}" }) {
            engine.positionMs() in 1L..1_500L
        }
        Thread.sleep(300L)
        assertTrue(listener.events.none { it == EngineEvent.Completed }, "${listener.events}")
        // Still decoding pictures after the wrap.
        val before: VideoFrame? = engine.frames.value
        awaitFrame { it !== before }
    }

    @Test
    fun settingsGivenBeforeLoadAreApplied() {
        assumeRealVideo()
        engine.setLooping(true)
        engine.setVolume(0f)
        engine.setSpeed(2f)
        load()

        // The settings are posted to the FX thread; read them back from JavaFX once they land.
        awaitTrue(message = { "settings ${inspect().describe()}" }) {
            inspect().let { it.volume == 0.0 && it.rate == 2.0 && it.cycleCount == INDEFINITE }
        }

        // And they take effect: at double speed a second of wall clock covers about two of media
        // (normal speed would cover one; the clip is 3 s, so this ends before the loop wraps).
        engine.seekTo(0L)
        engine.start()
        awaitTrue(message = { "position ${engine.positionMs()}" }) { engine.positionMs() >= 100L }
        val from: Long = engine.positionMs()
        Thread.sleep(1_000L)
        val covered: Long = engine.positionMs() - from
        assertTrue(covered >= 1_500L, "covered $covered ms of media in 1 s at speed 2")

        // Looping: past the end, the playhead wraps around without completing.
        engine.seekTo(2_600L)
        awaitTrue(timeoutMs = 6_000L, message = { "position ${engine.positionMs()}" }) {
            engine.positionMs() in 1L..1_500L
        }
        assertTrue(listener.events.none { it == EngineEvent.Completed }, "${listener.events}")
    }

    @Test
    fun speedSetWhilePausedHoldsAfterResuming() {
        assumeRealVideo()
        load()
        // Played from 2 s, so every playhead read before the seek back to 0 below is 2 s or more.
        // JavaFX seeks asynchronously, and its first reading after a seek can still show the old
        // playhead; a reading under 1.5 s can then only be one taken after the seek.
        engine.seekTo(2_000L)
        engine.start()
        awaitTrue(message = { "position ${engine.positionMs()}" }) { engine.positionMs() >= 2_100L }
        engine.pause()
        // Set while paused: on macOS, play() alone would restart the native player at speed 1.
        engine.setSpeed(2f)
        engine.seekTo(0L)
        engine.start()
        awaitTrue(message = { "position ${engine.positionMs()}" }) { engine.positionMs() in 100L until 1_500L }
        val from: Long = engine.positionMs()
        Thread.sleep(1_000L)
        // From under 1.5 s, the end of the 3 s clip (where the playhead stops) is still 1.5 s on.
        val covered: Long = engine.positionMs() - from
        assertTrue(covered >= 1_500L, "covered $covered ms of media in 1 s at speed 2")
    }

    @Test
    fun aPlayheadReadBeforeASeekLandsDoesNotReplaceItsTarget() {
        assumeRealVideo()
        load()
        engine.start()
        awaitTrue(message = { "position ${engine.positionMs()}" }) { engine.positionMs() >= 500L }

        // Hold the FX thread while the source plays on. JavaFX keeps polling the native playhead
        // every 100 ms and queues each reading there, so readings of the pre-seek playhead are
        // waiting ahead of the seek below when the thread is let go — as on a loaded machine.
        val holding = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        Platform.runLater {
            holding.countDown()
            letGo.await(LOAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
        assertTrue(holding.await(LOAD_TIMEOUT_MS, TimeUnit.MILLISECONDS), "the FX thread did not run the hold")
        Thread.sleep(500L)

        engine.pause()
        engine.seekTo(0L)
        assertEquals(0L, engine.positionMs(), "right after seekTo")
        // Queued right behind the seek, so it runs once the stale readings and the seek have run,
        // before JavaFX's next reading of the moved playhead.
        var afterSeek: Long = -1L
        val probed = CountDownLatch(1)
        Platform.runLater {
            afterSeek = engine.positionMs()
            probed.countDown()
        }
        letGo.countDown()
        assertTrue(probed.await(LOAD_TIMEOUT_MS, TimeUnit.MILLISECONDS), "the FX thread did not run the probe")

        assertEquals(0L, afterSeek, "a reading taken before the seek replaced its target")
    }

    @Test
    fun settingsChangedAfterLoadReachThePlayer() {
        assumeRealVideo()
        load()
        engine.setVolume(0.25f)
        engine.setSpeed(0.5f)
        engine.setLooping(true)
        awaitTrue(message = { "settings ${inspect().describe()}" }) {
            inspect().let { it.volume == 0.25 && it.rate == 0.5 && it.cycleCount == INDEFINITE }
        }

        engine.setLooping(false)
        awaitTrue(message = { "settings ${inspect().describe()}" }) { inspect().cycleCount == 1 }
    }

    @Test
    fun aCallOnTheFxThreadDoesNotOvertakeOneQueuedFromAnotherThreadBeforeIt() {
        assumeRealVideo()
        load()
        // start() from another thread is queued on the FX thread; pause() right after it, made on
        // the FX thread itself (where engine callbacks arrive), must still land after it — or the
        // source plays on while the player above says Paused.
        onFxThread {
            thread { engine.start() }.join()
            engine.pause()
        }
        Thread.sleep(500L) // let JavaFX settle on whichever status the calls left it in
        val held: Long = engine.positionMs()
        Thread.sleep(300L)

        assertTrue(inspect().status != "PLAYING", "the later pause() must win: ${inspect().describe()}")
        assertTrue(abs(engine.positionMs() - held) <= 50L, "moved from $held to ${engine.positionMs()}")
    }

    @Test
    fun settingsMadeOnTheFxThreadAfterOnesQueuedFromAnotherThreadWin() {
        assumeRealVideo()
        load()
        onFxThread {
            thread {
                engine.setVolume(0.1f)
                engine.setSpeed(2f)
                engine.setLooping(true)
            }.join()
            engine.setVolume(0.7f)
            engine.setSpeed(0.5f)
            engine.setLooping(false)
        }
        // Read on the FX thread, so behind everything queued above.
        val settled: FxPlayback.Inspection = inspect()

        assertEquals(0.7f.toDouble(), settled.volume, settled.describe())
        assertEquals(0.5, settled.rate, settled.describe())
        assertEquals(1, settled.cycleCount, settled.describe())
    }

    @Test
    fun theFramePulseStopsForAudioOnlyMediaAndWhileAPictureIsSettled() {
        load(VideoSource.Asset("silence-8khz-1s.wav"))
        awaitTrue(message = { "an audio-only source never needs the pulse: ${inspect().describe()}" }) {
            !inspect().pulsing
        }
        engine.start()
        Thread.sleep(300L)
        assertFalse(inspect().pulsing, "playing audio has no picture to copy either")
    }

    @Test
    fun theFramePulseStopsOncePausedOnAPictureAndRestartsOnPlayAndSeek() {
        assumeRealVideo()
        load()
        awaitFrame()
        awaitTrue(message = { "a settled picture needs no pulse: ${inspect().describe()}" }) {
            !inspect().pulsing
        }

        engine.seekTo(1_000L)
        awaitTrue(message = { "a seek must copy the new picture: ${inspect().describe()}" }) {
            inspect().pulsing
        }
        awaitTrue(message = { "and settle again: ${inspect().describe()}" }) { !inspect().pulsing }

        engine.start()
        awaitTrue(message = { "playing needs the pulse: ${inspect().describe()}" }) { inspect().pulsing }
    }

    @Test
    fun playingAgainAfterThePulseSettledKeepsProducingFrames() {
        assumeRealVideo()
        load()
        awaitFrame()
        awaitTrue(message = { "settled: ${inspect().describe()}" }) { !inspect().pulsing }
        val settled: VideoFrame? = engine.frames.value

        engine.start()

        awaitTrue(message = { "no new frame after play(): ${inspect().describe()}" }) {
            engine.frames.value.let { it != null && it !== settled }
        }
        Thread.sleep(1_000L)
        assertTrue(inspect().pulsing || inspect().status != "PLAYING", "pulse must run while playing")
    }

    @Test
    fun releaseIsIdempotentAndClearsEverything() {
        assumeRealVideo()
        load()
        engine.start()
        awaitFrame()

        engine.release()
        engine.release()

        assertNull(engine.frames.value)
        assertEquals(0L, engine.durationMs())
        assertEquals(0L, engine.positionMs())
        assertEquals(0L, engine.bufferedPositionMs())
        // Transport calls after release are tolerated.
        engine.start()
        engine.seekTo(100L)
        engine.pause()
    }

    @Test
    fun nothingReachesTheListenerOrTheFramesAfterRelease() {
        assumeRealVideo()
        load()
        engine.seekTo(2_500L)
        engine.start()
        awaitFrame()

        engine.release()
        val eventsAtRelease: Int = listener.events.size
        // Longer than the rest of the clip: its end, and any queued frame, would arrive in here.
        Thread.sleep(1_000L)
        assertEquals(eventsAtRelease, listener.events.size, "${listener.events}")
        assertNull(engine.frames.value)
    }

    @Test
    fun loadAfterReleaseWorks() {
        assumeRealVideo()
        load()
        engine.release()

        load()
        engine.start()
        awaitFrame()
        assertTrue(abs(engine.durationMs() - TestClip.DURATION_MS) <= 100L)
    }

    @Test
    fun loadingANewSourceReplacesTheOldOne() {
        assumeRealVideo()
        load()
        engine.seekTo(2_500L)
        engine.start()
        load(VideoSource.File(TestClip.copyToTempFile().absolutePath))
        Thread.sleep(1_000L) // the first source would have completed in here
        assertTrue(listener.events.none { it == EngineEvent.Completed }, "${listener.events}")
    }

    @Test
    fun cancellingALoadLeavesNothingPlayable() = runBlocking {
        assumeRealVideo()
        val job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            engine.load(VideoSource.Asset(TestClip.ASSET))
        }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)

        Thread.sleep(500L) // anything the cancelled load left running would report in here
        assertEquals(0L, engine.durationMs())
        assertNull(engine.frames.value)
        assertTrue(listener.events.isEmpty(), "${listener.events}")

        // And the engine is still usable.
        withTimeout(LOAD_TIMEOUT_MS) { engine.load(VideoSource.Asset(TestClip.ASSET)) }
        assertTrue(engine.durationMs() > 0L)
    }

    @Test
    fun releaseDuringALoadFailsThatLoad() = runBlocking {
        assumeRealVideo()
        val loading = async(Dispatchers.Default) {
            runCatching { engine.load(VideoSource.Asset(TestClip.ASSET)) }
        }
        engine.release()
        val result: Result<Unit> = withTimeout(LOAD_TIMEOUT_MS) { loading.await() }
        // Either the release landed before the load began (the load then succeeds on a clean
        // engine) or during it — and then the load must not report success.
        result.exceptionOrNull()?.let { error ->
            assertTrue(
                error is VideoPlayerReleasedException || error is CancellationException,
                "unexpected $error",
            )
            assertEquals(0L, engine.durationMs())
        }
        Unit
    }

    @Test
    fun everyFrameOwnsItsPixels() {
        assumeRealVideo()
        load()
        engine.start()
        // A consumer may hold any frame for as long as it likes (the flow is conflated): no two
        // frames may share an array, or a later frame would be written over one still being drawn.
        val frames: MutableList<VideoFrame> = mutableListOf(awaitFrame())
        repeat(5) { frames += awaitFrame { candidate -> frames.none { it === candidate } } }
        for (i in frames.indices) {
            for (j in i + 1 until frames.size) {
                assertTrue(frames[i].pixels !== frames[j].pixels, "frames $i and $j share an array")
            }
        }
        // The first frame still holds its picture after the others were produced.
        val centre: Int = frames.first().pixels[(TestClip.HEIGHT / 2) * TestClip.WIDTH + TestClip.WIDTH / 2]
        assertTrue((centre shr 16) and 0xFF > 180, "centre pixel #${Integer.toHexString(centre)}")
        assertNotNull(engine.frames.value)
    }

    /** Runs [block] on the FX thread and waits for it, rethrowing what it threw. */
    private fun onFxThread(block: () -> Unit) {
        val done = CountDownLatch(1)
        var failure: Throwable? = null
        Platform.runLater {
            try {
                block()
            } catch (e: Throwable) {
                failure = e
            } finally {
                done.countDown()
            }
        }
        assertTrue(done.await(LOAD_TIMEOUT_MS, TimeUnit.MILLISECONDS), "the FX thread did not run the block")
        failure?.let { throw it }
    }

    private fun inspect(): FxPlayback.Inspection =
        assertNotNull(runBlocking { engine.inspectPlayback() }, "nothing loaded")

    private fun FxPlayback.Inspection.describe(): String =
        "volume=$volume rate=$rate cycleCount=$cycleCount status=$status pulsing=$pulsing"

    private fun VideoFrame.describe(): String = "${width}x$height"

    private companion object {
        const val LOAD_TIMEOUT_MS: Long = 10_000L

        /** `MediaPlayer.INDEFINITE`, without touching a JavaFX class from a test constant. */
        const val INDEFINITE: Int = -1
    }
}
