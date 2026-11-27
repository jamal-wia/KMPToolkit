package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.rate
import platform.AVFoundation.volume
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager

/**
 * Unit I, round 1 (attack character catalogue): `PlaybackEngine` "Every method except load returns without waiting
 * for native work" (here: while the main queue does not turn), position getters that never go backwards or past the
 * end during uninterrupted playback, an engine that manages the audio session, and unusual file names.
 */
@OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)
class AvPlayerEngineEdgesAdvI1Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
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

    /** Every method returns without waiting for the main queue; the calls then take effect in the order made. */
    @Test
    fun everyMethodReturnsWhileMainIsBlockedAndTheCallsTakeEffectInOrder() {
        val engine: AvPlayerEngine = newEngine()
        runPumped { engine.load(AudioSource.File(movie.path)) }
        val player: AVPlayer = checkNotNull(engine.loadedPlayer)

        onBackgroundWhileMainIsBlocked {
            engine.setListener(EventLog())
            engine.setVolume(0.1f)
            engine.setSpeed(1.5f)
            engine.start()
            engine.seekTo(500L)
            engine.pause()
            engine.setVolume(0.6f)
            engine.setLooping(true)
            engine.durationMs()
            engine.positionMs()
        }
        pumpMainSlices(slices = 6) { }

        assertTrue(abs(player.volume - 0.6f) < 0.001f, "the last volume must win: ${player.volume}")
        assertEquals(0f, player.rate, "the pause made after the start must win")
        assertTrue(engine.positionMs() in 490L..600L, "position ${engine.positionMs()}")
        engine.release()
        pumpMainSlices(slices = 3) { }
    }

    /** An engine that manages the audio session loads, releases and loads again. */
    @Test
    fun anEngineThatManagesTheAudioSessionLoadsTwiceOnTheSimulator() = runPumped {
        val engine = AvPlayerEngine(
            assetBundle = NSBundle.mainBundle,
            assetSubdirectories = emptyList(),
            managesAudioSession = true,
        )
        repeat(2) {
            engine.load(AudioSource.File(movie.path))
            assertTrue(engine.durationMs() > 0L, "the managed-session load must report a length")
            engine.release()
        }
    }

    /** A path with spaces, a percent sign and non-ASCII letters is a file path, not a URL string. */
    @Test
    fun aFilePathWithSpacesPercentSignsAndUnicodeLoads() = runPumped {
        val directory: String = movie.path.substringBeforeLast("/")
        val odd = "$directory/dir with space %41/файл #1.mov"
        check(
            NSFileManager.defaultManager.createDirectoryAtPath(
                odd.substringBeforeLast("/"),
                withIntermediateDirectories = true,
                attributes = null,
                error = null,
            ),
        ) { "no directory" }
        check(NSFileManager.defaultManager.copyItemAtPath(movie.path, toPath = odd, error = null)) { "no copy" }
        val engine: AvPlayerEngine = newEngine()
        engine.load(AudioSource.File(odd))
        assertTrue(engine.durationMs() > 0L, "the odd path must load")
        engine.release()
    }

    /** During uninterrupted playback the position never goes backwards and never passes the end by more than a frame. */
    @Test
    fun thePositionNeverGoesBackwardsOrPastTheEndWhilePlayingToTheEnd() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val duration: Long = engine.durationMs()
        engine.start()
        var previous = 0L
        awaitCondition("the completion (position ${engine.positionMs()})") {
            val position: Long = engine.positionMs()
            check(position >= previous) { "the position went backwards: $previous -> $position" }
            check(position <= duration + SilentMovieFixture.FRAME_MS) { "the position $position passed the end $duration" }
            previous = position
            log.outcomes.isNotEmpty()
        }
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    /** A seek while playing never lets the getter fall back below the target (the hold, then the real playhead). */
    @Test
    fun aSeekWhilePlayingNeverLetsThePositionFallBelowTheTarget() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(SilentMovieFixture.create(durationMs = 4_000).also { extra ->
            // The fixture directory is the test's own; the extra movie is removed with the engine at the end.
            extras += extra
        }.path))
        engine.start()
        awaitCondition("the playhead to pass 200 ms") { engine.positionMs() > 200L }
        engine.seekTo(1_500L)
        var lowest = Long.MAX_VALUE
        awaitCondition("the playhead to pass 2000 ms (lowest $lowest)") {
            val position: Long = engine.positionMs()
            if (position < lowest) lowest = position
            position > 2_000L
        }
        assertTrue(lowest >= 1_499L, "after seekTo(1500) the position fell to $lowest")
        engine.release()
    }

    /**
     * "While a seek is pending the position reported is the target": after a seeded storm of seeks from alternating
     * threads (some while playing, some while paused) the last seek's hold must end, so a playing playhead moves on.
     */
    @Test
    fun afterAStormOfSeeksThePositionFollowsThePlayheadAgain() = runPumped {
        val seed = 7_001
        val random = kotlin.random.Random(seed)
        val engine: AvPlayerEngine = newEngine()
        val longer: SilentMovieFixture = SilentMovieFixture.create(durationMs = 6_000).also { extras += it }
        engine.load(AudioSource.File(longer.path))
        repeat(400) { step: Int ->
            val dispatcher = if (random.nextBoolean()) Dispatchers.Main else Dispatchers.Default
            val target: Long = random.nextLong(0L, 5_000L)
            val op: Int = random.nextInt(4)
            kotlinx.coroutines.withContext(dispatcher) {
                when (op) {
                    0 -> engine.start()
                    1 -> engine.pause()
                    else -> engine.seekTo(target)
                }
            }
            check(engine.positionMs() >= 0L) { "negative position (seed $seed, step $step)" }
        }
        engine.seekTo(1_000L)
        engine.start()
        awaitCondition("the playhead to follow again after the storm (position ${engine.positionMs()}, seed $seed)") {
            engine.positionMs() > 1_600L
        }
        engine.release()
    }

    /**
     * "A completion describes the playhead when it was reported": a start with the playhead already at the end must
     * end the source (completion) instead of leaving a player that plays nothing and never says so.
     */
    @Test
    fun aStartWithThePlayheadAlreadyAtTheEndCompletes() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val duration: Long = engine.durationMs()
        engine.seekTo(duration)
        engine.start()
        awaitCondition("a completion after starting at the end (position ${engine.positionMs()}, duration $duration)") {
            log.outcomes.isNotEmpty()
        }
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    /** The same through the player: seek past the end while Ready (clamped to the length), then play. */
    @Test
    fun aPlayerSoughtToItsEndThenPlayedReachesCompleted() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(positionUpdateIntervalMs = 50L), Dispatchers.Default)
        try {
            player.prepare(AudioSource.File(movie.path))
            player.seekTo(Long.MAX_VALUE / 1_000_000L)
            player.play()
            awaitCondition("Completed or a Playing that moves (state ${player.stateFlow.value})") {
                player.stateFlow.value is PlayerState.Completed
            }
        } finally {
            player.release()
        }
    }

    private val extras: MutableList<SilentMovieFixture> = mutableListOf()

    @AfterTest
    fun deleteExtras() {
        extras.forEach { it.delete() }
    }
}
