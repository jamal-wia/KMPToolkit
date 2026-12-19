package io.github.jamal_wia.kmptoolkit.video.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.currentItem
import platform.AVFoundation.rate
import platform.Foundation.NSBundle
import platform.Foundation.NSDate
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * The end of a source against seeks and the looping restart, on real playback: the same cases as the audio player's
 * engine. Contract (`VideoPlaybackEngine`): a completion describes the playhead when it was reported, a looping source
 * restarts without one, and an engine that stops at its end resumes from the seek target.
 */
class AvPlayerVideoEngineSeekEndTest {

    private val movie: String by lazy { writeTestMovie("kmptoolkit-video-seek-end-test", frameCount = FRAMES) }

    private class Ends : VideoPlaybackEngineListener {
        val outcomes: MutableList<String> = mutableListOf()
        override fun onCompleted() {
            outcomes += "completed"
        }

        override fun onFailed(cause: Throwable) {
            outcomes += "failed"
        }

        override fun onBufferingChanged(isBuffering: Boolean) = Unit
        override fun onVideoSizeChanged(size: VideoSize?) = Unit
        override fun onStartRefused(refusal: PlaybackRefusedException) = Unit
    }

    private fun loaded(ends: Ends, looping: Boolean = false): AvPlayerVideoEngine {
        val path: String = movie
        val engine = AvPlayerVideoEngine(
            assetBundle = NSBundle.mainBundle,
            assetSubdirectories = emptyList(),
            managesAudioSession = false,
        )
        engine.setLooping(looping)
        engine.setListener(ends)
        runOnMainLoop { engine.load(VideoSource.File(path)) }
        return engine
    }

    private fun AvPlayerVideoEngine.item(): AVPlayerItem = checkNotNull(player.currentItem)

    private fun pumpUntil(what: String, condition: () -> Boolean) {
        assertTrue(pumpMainLoopUntil(HANG_BOUND_SECONDS, condition), "Timed out: $what")
    }

    /** Lets the main queue turn for a while, so that anything wrongly on its way has a chance to show. */
    private fun turnMain() {
        repeat(TURNS) { NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.02)) }
    }

    private fun postPlayedToEnd(item: AVPlayerItem) {
        NSNotificationCenter.defaultCenter.postNotificationName(
            AVPlayerItemDidPlayToEndTimeNotification,
            `object` = item,
            userInfo = null,
        )
    }

    private fun pumpUntilPlaying(engine: AvPlayerVideoEngine) {
        pumpUntil("playback to advance") { engine.positionMs() in 100L..(DURATION_MS - 500L) }
    }

    /** Seeks as if the clock stood on an end whose report AVFoundation still owes, and waits for the seek. */
    private fun seekFromAnUnreportedEnd(engine: AvPlayerVideoEngine, targetMs: Long) {
        val realClock: (AVPlayerItem) -> Long = engine.clockMsOf
        engine.clockMsOf = { DURATION_MS }
        engine.seekTo(targetMs)
        engine.clockMsOf = realClock
        pumpUntil("the seek to complete") { !engine.hasPendingSeek }
    }

    private fun assertCompletesOnceLater(ends: Ends) {
        pumpUntil("the later real end") { ends.outcomes.isNotEmpty() }
        turnMain()
        assertEquals(listOf("completed"), ends.outcomes)
    }

    @Test
    fun anEndReportedAfterTheSeekThatLeftItCompletedIsNotACompletion() {
        val ends = Ends()
        val engine: AvPlayerVideoEngine = loaded(ends)
        engine.start()
        pumpUntilPlaying(engine)
        seekFromAnUnreportedEnd(engine, 500L)
        postPlayedToEnd(engine.item())
        assertTrue(ends.outcomes.isEmpty(), "the superseded end was reported: ${ends.outcomes}")
        pumpUntil("the playback to go on from the target") { engine.positionMs() in 700L..1_500L }
        assertCompletesOnceLater(ends)
        engine.release()
    }

    @Test
    fun anEndReportedAfterTwoSeeksAwayIsNotACompletion() {
        val ends = Ends()
        val engine: AvPlayerVideoEngine = loaded(ends)
        engine.start()
        pumpUntilPlaying(engine)
        seekFromAnUnreportedEnd(engine, 500L)
        engine.seekTo(800L)
        pumpUntil("the second seek to complete") { !engine.hasPendingSeek }
        postPlayedToEnd(engine.item())
        assertTrue(ends.outcomes.isEmpty(), "the superseded end was reported: ${ends.outcomes}")
        assertCompletesOnceLater(ends)
        engine.release()
    }

    @Test
    fun anEndQueuedAheadOfASeekAwayIsNotACompletion() {
        val ends = Ends()
        val engine: AvPlayerVideoEngine = loaded(ends)
        val item: AVPlayerItem = engine.item()
        engine.start()
        pumpUntilPlaying(engine)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackgroundThread { engine.seekTo(500L) }
        turnMain()
        assertTrue(ends.outcomes.isEmpty(), "the superseded end was reported: ${ends.outcomes}")
        assertCompletesOnceLater(ends)
        engine.release()
    }

    @Test
    fun aPauseAfterTheSupersedingSeekKeepsTheSourcePaused() {
        val ends = Ends()
        val engine: AvPlayerVideoEngine = loaded(ends)
        val item: AVPlayerItem = engine.item()
        engine.start()
        pumpUntilPlaying(engine)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackgroundThread {
            engine.seekTo(500L)
            engine.pause()
        }
        turnMain()
        assertEquals(0f, engine.player.rate)
        assertTrue(ends.outcomes.isEmpty(), "${ends.outcomes}")
        engine.release()
    }

    @Test
    fun aLoopingRestartDoesNotOverrideASeekAwayThatLeftTheEnd() {
        val ends = Ends()
        val engine: AvPlayerVideoEngine = loaded(ends, looping = true)
        engine.start()
        pumpUntilPlaying(engine)
        seekFromAnUnreportedEnd(engine, 1_000L)
        postPlayedToEnd(engine.item())
        assertTrue(engine.positionMs() >= 1_000L, "the restart ran over the seek: ${engine.positionMs()}")
        assertTrue(ends.outcomes.isEmpty(), "${ends.outcomes}")
        engine.release()
    }

    @Test
    fun aPausedLoopingSourceStaysOnTheEndItWasSoughtOntoAndGoesRoundOnStart() {
        val ends = Ends()
        val engine: AvPlayerVideoEngine = loaded(ends, looping = true)
        engine.seekTo(DURATION_MS)
        pumpUntil("the seek to complete") { !engine.hasPendingSeek }
        postPlayedToEnd(engine.item())
        turnMain()
        assertEquals(DURATION_MS, engine.positionMs())
        engine.start()
        pumpUntil("the restarted source to play") { engine.positionMs() in 100L..800L }
        assertTrue(ends.outcomes.isEmpty(), "${ends.outcomes}")
        engine.release()
    }

    @Test
    fun aPlayingSourceSeekedToItsEndCompletesExactlyOnce() {
        val ends = Ends()
        val engine: AvPlayerVideoEngine = loaded(ends)
        engine.start()
        pumpUntilPlaying(engine)
        engine.seekTo(DURATION_MS)
        assertCompletesOnceLater(ends)
        engine.release()
    }

    @Test
    fun nothingStartsACompletedSourceByItself() {
        val ends = Ends()
        val engine: AvPlayerVideoEngine = loaded(ends)
        engine.start()
        pumpUntil("the completion") { ends.outcomes.isNotEmpty() }
        engine.seekTo(500L)
        turnMain()
        assertEquals(0f, engine.player.rate)
        assertEquals(500L, engine.positionMs())
        assertEquals(listOf("completed"), ends.outcomes)
        engine.release()
    }

    private companion object {
        const val FRAMES: Int = 2 * TEST_MOVIE_FPS
        const val DURATION_MS: Long = 2_000L
        const val HANG_BOUND_SECONDS: Double = 20.0
        const val TURNS: Int = 20
    }
}
