package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryAmbient
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.rate
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/** Unit I, round 6 fixes: the invariants behind r6-S1, r6-S2 and r6-S3 beyond the breaker's own cases. */
@OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)
class AvPlayerEngineAdvI6FixTest {

    private lateinit var movie: SilentMovieFixture
    private lateinit var bundleRoot: String

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create(durationMs = 2_000)
        bundleRoot = movie.path.substringBeforeLast("/") + "/bundle"
        val files: NSFileManager = NSFileManager.defaultManager
        for (directory: String in listOf(bundleRoot, "$bundleRoot/sub", "$bundleRoot/dir.v2", "$bundleRoot/extra")) {
            check(files.createDirectoryAtPath(directory, true, null, null))
        }
        for (name: String in EXISTING + "extra/only.mov") {
            check(files.copyItemAtPath(movie.path, "$bundleRoot/$name", null))
        }
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private fun <T> onBackgroundWhileMainIsBlocked(block: () -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val result: Deferred<T> = scope.async { block() }
            return runBlocking { withTimeout(5_000L) { result.await() } }
        } finally {
            scope.cancel()
        }
    }

    private fun loadAsset(path: String): Throwable? {
        val engine = AvPlayerEngine(checkNotNull(NSBundle.bundleWithPath(bundleRoot)), listOf("extra"), false)
        try {
            return runPumped { runCatching { withTimeout(10_000L) { engine.load(AudioSource.Asset(path)) } } }
                .exceptionOrNull()
        } finally {
            engine.release()
        }
    }

    @Test
    fun everyPathThatNamesAFileOfTheBundleLoads() {
        val failed: List<String> = (EXISTING + "only.mov").mapNotNull { path: String ->
            loadAsset(path)?.let { failure: Throwable -> "'$path' $failure" }
        }
        assertEquals(emptyList(), failed)
    }

    @Test
    fun noPathThatNamesNoFileOfTheBundleIsResolved() {
        val accepted: List<String> = listOf(
            "", " ", ".", "..", "/", ".mov", "..mov", "chime", "chime.", "chime.mov.", "chime..mov",
            "chime.mov.mov", "chime.mov/", ".mp3", "sub", "sub/", "sub/.mov", "sub/tone", "sub/tone.",
            "dir.v2/tone", "dir.v2/.mov", "extra/.mov", "only", ".MOV",
        ).mapNotNull { path: String ->
            val failure: Throwable? = loadAsset(path)
            if (failure is IllegalArgumentException) null else "'$path' ${failure ?: "loaded"}"
        }
        assertEquals(emptyList(), accepted)
    }

    /** A caller on the main dispatcher resumes only after the queued body, which must see the cancellation itself. */
    @Test
    fun aLoadCancelledByAMainThreadCallerBeforeItsBodyRunsDoesNotActivateTheAudioSession() {
        val session: AVAudioSession = AVAudioSession.sharedInstance()
        session.setCategory(AVAudioSessionCategoryAmbient, error = null)
        val engine = AvPlayerEngine(NSBundle.mainBundle, emptyList(), managesAudioSession = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            // Undispatched on the main thread: load queues its body on main and suspends before anything pumps.
            val loading: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                engine.load(AudioSource.File(movie.path))
            }
            loading.cancel()
            pumpMainUntil("the cancelled load to end") { loading.isCompleted }
            pumpMainSlices(slices = 5) { }
            assertFalse(engine.hasPlayer)
            assertEquals(AVAudioSessionCategoryAmbient, session.category, "a dead load changed the audio session")
        } finally {
            scope.cancel()
            engine.release()
        }
    }

    private fun loadedLooping(log: EventLog): AvPlayerEngine {
        val engine: AvPlayerEngine = newEngine()
        engine.setLooping(true)
        engine.setListener(log)
        runPumped { engine.load(AudioSource.File(movie.path)) }
        return engine
    }

    /** The paused source stays at the end the app asked for, and a later start goes round. */
    @Test
    fun aPausedLoopingSourceSeekedPastAQueuedEndStaysThereAndGoesRoundOnTheNextStart() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedLooping(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackgroundWhileMainIsBlocked { engine.seekTo(engine.durationMs()) }
        pumpMainSlices(slices = 25) { }
        assertEquals(2_000L, engine.positionMs())
        assertEquals(0f, checkNotNull(engine.loadedPlayer).rate)
        engine.start()
        pumpMainUntil("the source to go round") { engine.positionMs() in 100L..1_500L }
        assertTrue(log.outcomes.isEmpty(), "a looping source reported an end: ${log.outcomes}")
        engine.release()
    }

    /** A pause called after the seek wins over the restart of a source that was playing. */
    @Test
    fun aPauseAfterASeekToTheEndBehindALoopingEndKeepsTheSourceAtTheEnd() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedLooping(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        engine.start()
        pumpMainUntil("playback to advance") { engine.positionMs() in 100L..1_500L }
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackgroundWhileMainIsBlocked {
            engine.seekTo(2_000L)
            engine.pause()
        }
        pumpMainSlices(slices = 25) { }
        assertEquals(2_000L, engine.positionMs())
        assertEquals(0f, checkNotNull(engine.loadedPlayer).rate)
        assertTrue(log.outcomes.isEmpty())
        engine.release()
    }

    /**
     * AVFoundation posts an end of its own for a seek onto the end, which can be delivered after that seek completed
     * and after a pause called behind it: the paused source stays where the seek put it, and a later start goes round.
     */
    @Test
    fun aLateEndOfASeekOntoTheEndLeavesAPausedLoopingSourceThere() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedLooping(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        engine.start()
        pumpMainUntil("playback to advance") { engine.positionMs() in 100L..1_500L }
        onBackgroundWhileMainIsBlocked {
            engine.seekTo(2_000L)
            engine.pause()
        }
        pumpMainUntil("the seek onto the end to complete") { !engine.hasPendingSeek }
        postPlayedToEnd(item)
        pumpMainSlices(slices = 25) { }
        assertEquals(2_000L, engine.positionMs())
        assertEquals(0f, checkNotNull(engine.loadedPlayer).rate)
        engine.start()
        pumpMainUntil("the source to go round") { engine.positionMs() in 100L..1_500L }
        assertTrue(log.outcomes.isEmpty(), "a looping source reported an end: ${log.outcomes}")
        engine.release()
    }

    /**
     * AVPlayer does not post a second end for an item whose end it already posted with its clock past it, so a start
     * on a looping source kept at the end goes round by itself: the playhead is back at the beginning as start returns.
     */
    @Test
    fun aStartOnALoopingSourceKeptAtTheEndGoesRoundByItself() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedLooping(log)
        engine.start()
        pumpMainUntil("playback to advance") { engine.positionMs() in 100L..1_500L }
        onBackgroundWhileMainIsBlocked {
            engine.seekTo(2_000L)
            engine.pause()
        }
        pumpMainUntil("the seek onto the end to complete") { !engine.hasPendingSeek }
        pumpMainSlices(slices = 25) { }
        assertEquals(2_000L, engine.positionMs())
        engine.start()
        assertEquals(0L, engine.positionMs())
        pumpMainUntil("the source to go round") { engine.positionMs() in 100L..1_500L }
        assertTrue(log.outcomes.isEmpty(), "a looping source reported an end: ${log.outcomes}")
        engine.release()
    }

    /** The end of a seek onto the end that a later seek replaced can arrive after that later seek completed too. */
    @Test
    fun aLateEndOfASupersededSeekOntoTheEndDoesNotMoveAPausedLoopingSource() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedLooping(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        engine.start()
        pumpMainUntil("playback to advance") { engine.positionMs() in 100L..1_500L }
        onBackgroundWhileMainIsBlocked {
            engine.seekTo(2_000L)
            engine.seekTo(1_000L)
            engine.pause()
        }
        pumpMainUntil("the seek away from the end to complete") { !engine.hasPendingSeek }
        postPlayedToEnd(item)
        pumpMainSlices(slices = 25) { }
        assertEquals(1_000L, engine.positionMs())
        assertEquals(0f, checkNotNull(engine.loadedPlayer).rate)
        assertTrue(log.outcomes.isEmpty())
        engine.release()
    }

    /** The restart a start makes at the end does not replace a seek accepted before that start was applied. */
    @Test
    fun aStartAtTheEndDoesNotReplaceASeekAcceptedBeforeItIsApplied() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedLooping(log)
        engine.seekTo(2_000L)
        pumpMainUntil("the seek onto the end to complete") { !engine.hasPendingSeek }
        val seen: MutableStateFlow<Long?> = MutableStateFlow(null)
        onBackgroundWhileMainIsBlocked {
            engine.start()
            // Queued between the start and the seek that follows it.
            dispatch_async(dispatch_get_main_queue()) { seen.value = engine.positionMs() }
            engine.seekTo(1_000L)
        }
        pumpMainUntil("the probe to run") { seen.value != null }
        assertEquals(1_000L, seen.value)
        assertTrue(log.outcomes.isEmpty())
        engine.release()
    }

    /** The item's clock can run a moment past the end before a pause takes hold; the playhead reported does not. */
    @Test
    fun anItemClockPastTheEndIsReportedAsTheEnd() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedLooping(log)
        val readings: List<Long> = listOf(1_999L, 2_000L, 2_001L, 2_500L).map { clock: Long ->
            engine.clockMsOf = { clock }
            engine.refreshNow()
            engine.positionMs()
        }
        assertEquals(listOf(1_999L, 2_000L, 2_000L, 2_000L), readings)
        engine.release()
    }

    /** A later seek away from the end is the playhead, whatever the looping end and the first seek asked for. */
    @Test
    fun aSeekAwayAfterASeekToTheEndBehindALoopingEndWins() {
        val log = EventLog()
        val engine: AvPlayerEngine = loadedLooping(log)
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        engine.start()
        pumpMainUntil("playback to advance") { engine.positionMs() in 100L..1_500L }
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        onBackgroundWhileMainIsBlocked {
            engine.seekTo(2_000L)
            engine.seekTo(1_000L)
            engine.pause()
        }
        pumpMainSlices(slices = 25) { }
        assertEquals(1_000L, engine.positionMs())
        assertTrue(log.outcomes.isEmpty())
        engine.release()
    }

    private companion object {
        val EXISTING: List<String> = listOf(
            "chime.mov", "two.part.name.mov", ".hidden.mov", "UPPER.MOV", "sub/tone.mov", "dir.v2/tone.mov",
        )
    }
}
