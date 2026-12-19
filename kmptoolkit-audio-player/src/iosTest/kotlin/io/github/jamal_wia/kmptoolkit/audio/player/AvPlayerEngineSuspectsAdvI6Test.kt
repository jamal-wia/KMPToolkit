package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryAmbient
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFoundation.AVPlayerItem
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/** Unit I, round 6: the suspects of breaker i-r6. */
@OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)
class AvPlayerEngineSuspectsAdvI6Test {

    private lateinit var movie: SilentMovieFixture

    /** A bundle of the test's own, next to the fixture (removed with it), holding one asset: `chime.mov`. */
    private lateinit var bundleRoot: String

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create(durationMs = 4_000)
        bundleRoot = movie.path.substringBeforeLast("/") + "/bundle"
        val files: NSFileManager = NSFileManager.defaultManager
        check(files.createDirectoryAtPath(bundleRoot, true, null, null))
        check(files.copyItemAtPath(movie.path, "$bundleRoot/chime.mov", null))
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

    private fun loadAsset(path: String): Result<Unit> {
        val engine = AvPlayerEngine(checkNotNull(NSBundle.bundleWithPath(bundleRoot)), emptyList(), false)
        try {
            return runPumped { runCatching { withTimeout(10_000L) { engine.load(AudioSource.Asset(path)) } } }
        } finally {
            engine.release()
        }
    }

    private fun assertNotInTheBundle(path: String) {
        assertTrue(loadAsset("chime.mov").isSuccess, "control: the one asset of the bundle loads")
        val missing: Throwable? = loadAsset("missing.mov").exceptionOrNull()
        assertTrue(missing is IllegalArgumentException, "control: a missing asset is refused, was $missing")
        val result: Result<Unit> = loadAsset(path)
        assertTrue(
            result.exceptionOrNull() is IllegalArgumentException,
            "Asset('$path') names no file of the bundle but ${if (result.isSuccess) "loaded another asset" else "failed with ${result.exceptionOrNull()}"}",
        )
    }

    /** S1. docs 05 (iOS): "IllegalArgumentException for an asset that is not in the bundle". */
    @Test
    fun anAssetPathWithoutANameIsNotResolvedToSomeOtherAsset() {
        assertNotInTheBundle(".mov")
    }

    /** S1. `AudioSource.Asset.path`: "including the file extension"; "On iOS the extension is required". */
    @Test
    fun anAssetPathWithAnEmptyExtensionIsNotResolvedToSomeOtherAsset() {
        assertNotInTheBundle("chime.mov.")
    }

    /**
     * S2. `PlaybackEngine.release`: "takes the loaded source out of service before it returns"; docs 05 (iOS): "A
     * `release()` that lands while a load is in flight ends that load at once". A load released before its main-thread
     * work began must not go on to change the process-wide audio session.
     */
    @Test
    fun aLoadReleasedBeforeItsMainThreadWorkDoesNotActivateTheAudioSession() {
        val session: AVAudioSession = AVAudioSession.sharedInstance()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            for (way: String in listOf("cancel", "release")) {
                session.setCategory(AVAudioSessionCategoryAmbient, error = null)
                assertEquals(AVAudioSessionCategoryAmbient, session.category, "control: the category was set")
                val engine = AvPlayerEngine(NSBundle.mainBundle, emptyList(), managesAudioSession = true)
                // Undispatched on the main thread: the body is queued on main and cannot start before this thread pumps.
                val loading: Deferred<Throwable?> = scope.async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { engine.load(AudioSource.File(movie.path)) }.exceptionOrNull()
                }
                if (way == "cancel") loading.cancel() else engine.release()
                assertTrue(loading.isCompleted, "$way: the load ended without main turning")
                var drained = false
                dispatch_async(dispatch_get_main_queue()) { drained = true }
                pumpMainUntil("main to drain") { drained }
                pumpMainSlices(slices = 5) { }
                assertFalse(engine.hasPlayer)
                assertEquals(AVAudioSessionCategoryAmbient, session.category, "$way: a dead load changed the audio session")
            }
            val live = AvPlayerEngine(NSBundle.mainBundle, emptyList(), managesAudioSession = true)
            runPumped {
                live.load(AudioSource.File(movie.path))
                live.start()
                awaitCondition("the start switched the category") { session.category == AVAudioSessionCategoryPlayback }
            }
            live.release()
        } finally {
            scope.cancel()
        }
    }

    /**
     * S3. docs 05 (iOS): "A `seekTo` is remembered as the playhead at once, so a position read right after it never shows
     * the old one"; the round 5 shape of r5-S2 with a seek exactly to the end of a paused looping source.
     */
    @Test
    fun aLoopingRestartQueuedBeforeASeekToTheEndDoesNotReplaceTheAcceptedTarget() {
        val engine: AvPlayerEngine = newEngine()
        engine.setLooping(true)
        runPumped { engine.load(AudioSource.File(movie.path)) }
        val item: AVPlayerItem = checkNotNull(engine.loadedItem)
        val end: Long = engine.durationMs()
        val between = AtomicInt(-1)
        val after = AtomicInt(-1)
        dispatch_async(dispatch_get_main_queue()) { postPlayedToEnd(item) }
        dispatch_async(dispatch_get_main_queue()) { between.value = engine.positionMs().toInt() }
        onBackgroundWhileMainIsBlocked { engine.seekTo(end) }
        assertEquals(end, engine.positionMs(), "control: the seek was accepted and answers at once")
        dispatch_async(dispatch_get_main_queue()) { after.value = engine.positionMs().toInt() }
        pumpMainUntil("both probes to run") { after.value != -1 && between.value != -1 }
        pumpMainSlices(slices = 20) { }
        val settled: Long = engine.positionMs()
        assertEquals(
            listOf(end, end, end),
            listOf(between.value.toLong(), after.value.toLong(), settled),
            "positions after the looping restart, after the seek block, and settled",
        )
        engine.release()
    }
}
