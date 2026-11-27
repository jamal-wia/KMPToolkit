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
