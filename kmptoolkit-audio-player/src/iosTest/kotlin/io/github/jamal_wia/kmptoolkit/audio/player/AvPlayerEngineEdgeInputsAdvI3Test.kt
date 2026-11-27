package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.rate
import platform.AVFoundation.volume
import platform.Foundation.NSFileManager

/**
 * Unit I, round 3 (contract-lawyer): odd inputs of the iOS engine, derived from `PlaybackEngine`:
 * "[load] reports failure by throwing, and must leave nothing playable behind", "Transport and settings calls tolerate
 * the wrong state and do not throw", "[setSpeed] ... Must not throw: a rate the platform refuses is ignored",
 * "[setVolume] ... Must not throw", durationMs/positionMs "return 0 when unknown, never a negative or NaN-derived value".
 * The speed range the player allows is any finite positive rate (`AudioPlayerConfig`), so the extremes below are in contract.
 */
@OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)
class AvPlayerEngineEdgeInputsAdvI3Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private val directory: String get() = movie.path.substringBeforeLast("/")

    private fun makeDirectory(path: String) {
        check(
            NSFileManager.defaultManager.createDirectoryAtPath(
                path,
                withIntermediateDirectories = true,
                attributes = null,
                error = null,
            ),
        ) { "no directory $path" }
    }

    private fun copyMovieTo(path: String) {
        makeDirectory(path.substringBeforeLast("/"))
        check(NSFileManager.defaultManager.copyItemAtPath(movie.path, toPath = path, error = null)) { "no copy to $path" }
    }

    /** File paths that are legal on APFS but look like something else to a URL parser still load as files. */
    @Test
    fun filePathsThatLookLikeUrlsOrNeedNormalizationLoadAsFiles() = runPumpedLong {
        val sub = "$directory/sub"
        val paths: List<String> = listOf(
            "$directory/hash#fragment.mov",
            "$directory/question?query=1.mov",
            "$directory/percent%2Fslash%20.mov",
            "$directory/emoji 🎵 ü ש.mov",
            "$directory/é-decomposed.mov",
            "$directory/${"n".repeat(240)}.mov",
            "$directory/semi;colon&amp=eq.mov",
            "$directory/backslash\\name.mov",
            "$sub/dir with spaces/nested/x.mov",
        )
        paths.forEach { path: String -> copyMovieTo(path) }
        // The same file reached through a dot-dot segment and through a composed-form name of the decomposed one.
        makeDirectory("$sub/other")
        val viaDotDot = "$sub/other/../hash-dd.mov"
        copyMovieTo("$sub/hash-dd.mov")
        val composedName = "$directory/é-decomposed.mov"
        val engine: AvPlayerEngine = newEngine()
        (paths + viaDotDot + composedName).forEach { path: String ->
            val outcome: Result<Unit> = runCatching {
                withTimeout(15_000L) { engine.load(AudioSource.File(path)) }
            }
            assertTrue(outcome.isSuccess, "the file $path did not load: ${outcome.exceptionOrNull()}")
            val duration: Long = engine.durationMs()
            assertTrue(
                duration in (movie.durationMs - 2 * SilentMovieFixture.FRAME_MS)..(movie.durationMs + 2 * SilentMovieFixture.FRAME_MS),
                "the file $path loaded with duration $duration instead of about ${movie.durationMs}",
            )
            assertEquals(0L, engine.positionMs(), "a fresh load starts at 0 ($path)")
            engine.release()
            assertEquals(0L, engine.durationMs(), "a released engine answers 0 ($path)")
        }
        // Control: a path that does not exist fails on the same engine, so a success above means a loaded file.
        val missing: Result<Unit> = runCatching { engine.load(AudioSource.File("$directory/never-created #?.mov")) }
        assertTrue(missing.isFailure, "control: a missing file must fail")
        assertFalse(engine.hasPlayer)
    }

    /** Sources that cannot be played fail by throwing and leave nothing, whatever their shape, and the engine stays usable. */
    @Test
    fun oddSourcesFailByThrowingAndLeaveNothingBehind() = runPumpedLong {
        makeDirectory("$directory/a-directory.mov")
        val sources: List<AudioSource> = listOf(
            AudioSource.File("$directory/a-directory.mov"),
            AudioSource.File("$directory/a-directory.mov/"),
            AudioSource.File("$directory/sub-missing/../missing.mov"),
            AudioSource.File(" "),
            AudioSource.Remote("http://[::1"),
            AudioSource.Remote("://"),
            AudioSource.Remote("http://"),
            AudioSource.Remote(" "),
            AudioSource.Remote("data:audio/mpeg;base64,AAAA"),
            AudioSource.Remote("ftp://localhost/none.m4a"),
            AudioSource.Remote("file://$directory/with space missing.mov"),
            AudioSource.Remote("file:///"),
            AudioSource.Asset("not-in-bundle.mp3"),
            AudioSource.Asset(""),
            AudioSource.Asset("."),
            AudioSource.Asset(".mp3"),
            AudioSource.Asset("trailing."),
            AudioSource.Asset("a/../b.mp3"),
            AudioSource.Asset("no-extension"),
        )
        val engine: AvPlayerEngine = newEngine()
        sources.forEach { source: AudioSource ->
            val outcome: Result<Unit> = try {
                withTimeout(15_000L) { runCatching { engine.load(source) } }
            } catch (timeout: TimeoutCancellationException) {
                throw AssertionError("the load of ${describe(source)} neither returned nor threw within 15 s")
            }
            assertTrue(outcome.isFailure, "the load of ${describe(source)} succeeded")
            assertFalse(engine.hasPlayer, "the failed load of ${describe(source)} left its session behind")
            assertEquals(0L, engine.durationMs(), "nothing loaded after ${describe(source)}")
            assertEquals(0L, engine.positionMs(), "nothing loaded after ${describe(source)}")
        }
        engine.load(AudioSource.File(movie.path))
        assertTrue(engine.durationMs() > 0L, "control: the engine must load a good source after the failures")
        engine.release()
    }

    private fun describe(source: AudioSource): String = when (source) {
        is AudioSource.File -> "File(${source.path})"
        is AudioSource.Remote -> "Remote(${source.url})"
        is AudioSource.Asset -> "Asset(${source.path})"
    }

    /**
     * `setVolume` over its whole range reaches the player and never breaks the engine (control: two different volumes read
     * back differently, so the read can see a change).
     */
    @Test
    fun volumesAcrossTheirRangeReachThePlayerAndTheGettersStayValid() = runPumpedLong {
        val engine: AvPlayerEngine = newEngine()
        engine.load(AudioSource.File(movie.path))
        engine.start()
        val volumes: List<Float> = listOf(0f, -0f, Float.MIN_VALUE, 0.25f, 0.5f, 0.99999994f, 1f, 0.75f, 0f, 1f)
        volumes.forEach { volume: Float ->
            engine.setVolume(volume)
            val read: Float = withContext(Dispatchers.Main) { checkNotNull(engine.loadedPlayer).volume }
            assertEquals(volume, read, 0.00001f, "AVPlayer.volume after setVolume($volume)")
            assertTrue(engine.positionMs() >= 0L && engine.durationMs() >= 0L)
        }
        engine.release()
    }

    /**
     * `setSpeed` at the ends of the finite positive range (`Float.MIN_VALUE`, `Float.MAX_VALUE`, 1e-10, 1e10), while playing and
     * while paused, never throws, never makes a getter negative, and the engine still pauses, seeks and releases.
     */
    @Test
    fun speedsAtTheEndsOfTheFinitePositiveRangeDoNotBreakTheEngine() = runPumpedLong {
        val engine: AvPlayerEngine = newEngine()
        val speeds: List<Float> = listOf(Float.MIN_VALUE, 1e-10f, 0.25f, 1e10f, Float.MAX_VALUE, 1f)
        speeds.forEach { speed: Float ->
            engine.load(AudioSource.File(movie.path))
            engine.setSpeed(speed) // paused
            engine.start()
            engine.setSpeed(speed) // playing
            engine.seekTo(100L)
            engine.pause()
            engine.setSpeed(speed)
            withContext(Dispatchers.Main) { }
            assertTrue(engine.positionMs() >= 0L, "position after speed $speed")
            assertTrue(engine.durationMs() > 0L, "duration after speed $speed")
            val rate: Float = withContext(Dispatchers.Main) { (engine.loadedPlayer as AVPlayer).rate }
            assertEquals(0f, rate, "a paused player reports rate 0 after speed $speed (setSpeed must not resume it)")
            engine.release()
        }
    }
}
