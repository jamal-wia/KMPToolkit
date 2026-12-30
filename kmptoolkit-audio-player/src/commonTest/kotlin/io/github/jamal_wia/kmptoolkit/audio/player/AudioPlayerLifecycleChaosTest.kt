package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Lifecycle chaos round 2: a source replaced while the one before it is still unwinding, a consumer
 * `Job` in the player's context, a prepare racing a release, a caller cancelled at the instant the
 * load finishes, pollers piling up over foreground/background churn, transport calls arriving
 * while a load is still running, and a leaked screen reference calling a released player.
 *
 * Every wait on real threads is bounded in real time; the jitter is seeded and the seed is in each
 * failure message.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerLifecycleChaosTest {

    private val first: AudioSource = AudioSource.Remote("https://example.test/first.mp3")
    private val second: AudioSource = AudioSource.Remote("https://example.test/second.mp3")
    private val third: AudioSource = AudioSource.Remote("https://example.test/third.mp3")

    /** Records the order of engine calls that matter for "who frees the engine when". */
    private class LoggingEngine(private val delegate: RecordingPlaybackEngine) : PlaybackEngine by delegate {
        val inner: RecordingPlaybackEngine get() = delegate
        val log: MutableList<String> = mutableListOf()
        var positionReads: Int = 0
        val listener: PlaybackEngineListener? get() = delegate.listener

        override suspend fun load(source: AudioSource) {
            // path-hygiene-ignore: PH3 the value is a URL, not a file path
            log += "load ${(source as AudioSource.Remote).url.substringAfterLast('/')}"
            try {
                delegate.load(source)
            } finally {
                // path-hygiene-ignore: PH3 the value is a URL, not a file path
                log += "unwound ${source.url.substringAfterLast('/')}"
            }
        }

        override fun positionMs(): Long {
            positionReads++
            return delegate.positionMs()
        }

        override fun release() {
            log += "release"
            delegate.release()
        }
    }

    // --- A source replaced while the one before it unwinds ---

    @Test
    fun `an unload during an unwinding load frees the engine before the next load starts`() =
        runTest(timeout = 30.seconds) {
            val inner = RecordingPlaybackEngine().apply {
                loadDelayMs = 1_000L
                unwindDelayMs = 500L
            }
            val engine = LoggingEngine(inner)
            val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))

            val preparingFirst: Job = launch { player.prepare(first) }
            runCurrent()
            assertEquals(1, inner.activeLoads, "the first load must be running")
            player.unload()
            val preparingSecond: Job = launch { player.prepare(second) }
            runCurrent()

            advanceTimeBy(400L)
            runCurrent()
            assertEquals(
                listOf("load first.mp3"),
                engine.log,
                "the second load, or the deferred free, ran while the first was still unwinding",
            )

            advanceTimeBy(200L)
            runCurrent()
            val release: Int = engine.log.indexOf("release")
            val secondLoad: Int = engine.log.indexOf("load second.mp3")
            assertTrue(release in 0 until secondLoad, "the engine must be freed before the second load: ${engine.log}")

            advanceTimeBy(1_000L)
            runCurrent()
            preparingFirst.join()
            preparingSecond.join()
            assertEquals(
                secondLoad,
                engine.log.lastIndexOf("load second.mp3"),
                "a release landed after the second load started: ${engine.log}",
            )
            assertTrue(
                engine.log.drop(secondLoad).none { it == "release" },
                "a release landed after the second load started: ${engine.log}",
            )
            assertEquals(0, inner.releasesDuringLoad)
            assertEquals(1, inner.maxConcurrentLoads)
            assertIs<PlayerState.Ready>(player.stateFlow.value)
            player.release()
        }

    @Test
    fun `three prepares in a row load the first and the last one on an engine that is never shared`() =
        runTest(timeout = 30.seconds) {
            val inner = RecordingPlaybackEngine().apply {
                loadDelayMs = 1_000L
                unwindDelayMs = 300L
            }
            val engine = LoggingEngine(inner)
            val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))

            val preparing: List<Job> = listOf(first, second, third).map { source: AudioSource ->
                launch { player.prepare(source) }.also { runCurrent() }
            }
            advanceTimeBy(300L)
            runCurrent()
            advanceTimeBy(1_100L)
            runCurrent()
            preparing.joinAll()

            assertEquals(1, inner.maxConcurrentLoads, "loads overlapped: ${engine.log}")
            assertEquals(0, inner.releasesDuringLoad, "released under a load: ${engine.log}")
            assertEquals(third, inner.loadedSources.last(), "the last prepare must win: ${engine.log}")
            assertIs<PlayerState.Ready>(player.stateFlow.value, "log ${engine.log}")
            assertEquals(0, inner.activeLoads)
            player.release()
        }

    // --- A consumer's Job ---

    @Test
    fun `releasing never cancels the consumers job and cancelling it never wedges the player`() =
        runTest(timeout = 30.seconds) {
            val consumer: Job = Job()
            val engine = RecordingPlaybackEngine()
            val player: AudioPlayer = createAudioPlayer(
                engine,
                AudioPlayerConfig(positionUpdateIntervalMs = 100L),
                StandardTestDispatcher(testScheduler) + consumer,
            )
            player.prepare(first)
            player.play()
            advanceTimeBy(250L)
            runCurrent()

            consumer.cancel()
            engine.position = 1_234L
            advanceTimeBy(150L)
            runCurrent()
            assertEquals(
                1_234L,
                (player.stateFlow.value as? PlayerState.Playing)?.currentPosition,
                "polling stopped when the consumer's job was cancelled",
            )
            player.pause()
            assertIs<PlayerState.Paused>(player.stateFlow.value)
            player.play()
            assertIs<PlayerState.Playing>(player.stateFlow.value)
            player.prepare(second)
            assertIs<PlayerState.Ready>(player.stateFlow.value)
            player.release()

            val survivor: Job = Job()
            val other: AudioPlayer = createAudioPlayer(
                RecordingPlaybackEngine(),
                AudioPlayerConfig(positionUpdateIntervalMs = 100L),
                StandardTestDispatcher(testScheduler) + survivor,
            )
            other.prepare(first)
            other.play()
            other.release()
            runCurrent()
            assertTrue(survivor.isActive, "release() cancelled the consumer's own job")
            survivor.cancel()
        }

    // --- Foreground and background ---

    @Test
    fun `play pause replay and stop never leave more than one poller running`() =
        runTest(timeout = 60.seconds) {
            val engine = LoggingEngine(RecordingPlaybackEngine(duration = 1_000_000L))
            val player: AudioPlayer = createAudioPlayer(
                engine,
                AudioPlayerConfig(positionUpdateIntervalMs = 100L),
                StandardTestDispatcher(testScheduler),
            )
            player.prepare(first)
            repeat(CYCLES * 4) { cycle: Int ->
                when (cycle % 4) {
                    0 -> player.play()
                    1 -> player.pause()
                    2 -> player.replay()
                    else -> player.stop()
                }
                if (cycle % 8 == 0) advanceTimeBy(30L)
            }
            player.play()
            runCurrent()
            val before: Int = engine.positionReads
            advanceTimeBy(1_000L)
            runCurrent()
            val ticks: Int = engine.positionReads - before
            assertTrue(ticks in 9..11, "ten polls expected over a second at 100 ms, saw $ticks: pollers piled up")
            player.release()
        }

    @Test
    fun `a play after completion and a speed change do not start a second poller`() =
        runTest(timeout = 60.seconds) {
            val engine = LoggingEngine(RecordingPlaybackEngine())
            val player: AudioPlayer = createAudioPlayer(
                engine,
                AudioPlayerConfig(positionUpdateIntervalMs = 100L),
                StandardTestDispatcher(testScheduler),
            )
            player.prepare(first)
            repeat(CYCLES) {
                player.play()
                requireNotNull(engine.listener).onCompleted()
                runCurrent()
                assertIs<PlayerState.Completed>(player.stateFlow.value)
                player.setPlaybackSpeed(1.5f)
                player.play()
                player.setPlaybackSpeed(1.0f)
                player.seekTo(10L)
            }
            runCurrent()
            val before: Int = engine.positionReads
            advanceTimeBy(1_000L)
            runCurrent()
            val ticks: Int = engine.positionReads - before
            assertTrue(ticks in 9..11, "ten polls expected over a second, saw $ticks")
            player.release()
        }

    @Test
    fun `transport calls made while a load is still running are ignored and the chosen speed survives`() =
        runTest(timeout = 30.seconds) {
            val engine = RecordingPlaybackEngine().apply { loadDelayMs = 1_000L }
            val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
            val preparing: Job = launch { player.prepare(first) }
            runCurrent()
            assertEquals(PlayerState.Preparing, player.stateFlow.value)

            // A screen coming back to the foreground while the source is still loading.
            player.pause()
            player.play()
            player.replay()
            player.stop()
            player.seekTo(500L)
            player.seekForward(100L)
            player.seekBackward(100L)
            player.setPlaybackSpeed(2.0f)
            assertEquals(PlayerState.Preparing, player.stateFlow.value)
            assertEquals(0, engine.started, "play() reached an engine that was still loading")
            assertTrue(engine.seekTargets.isEmpty(), "a seek reached an engine that was still loading: ${engine.seekTargets}")

            advanceTimeBy(1_000L)
            runCurrent()
            preparing.join()
            assertIs<PlayerState.Ready>(player.stateFlow.value)
            assertEquals(2.0f, engine.appliedSpeed, "the speed chosen during loading was lost")
            player.release()
        }

    // --- Re-entrancy: reacting to a state or position from inside the collector ---

    @Test
    fun `a playlist that prepares the next track from a Completed collector plays twenty tracks in order`() =
        runTest(timeout = 60.seconds) {
            val engine = LoggingEngine(RecordingPlaybackEngine().apply { loadDelayMs = 100L })
            val inner: RecordingPlaybackEngine = engine.inner
            val player: AudioPlayer = createAudioPlayer(
                engine,
                AudioPlayerConfig(positionUpdateIntervalMs = 50L),
                StandardTestDispatcher(testScheduler),
            )
            val tracks: List<AudioSource> = List(20) { AudioSource.Remote("https://example.test/track-$it.mp3") }
            var next = 1
            val collector: Job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                player.stateFlow.collect { state: PlayerState ->
                    if (state is PlayerState.Completed && next < tracks.size) {
                        val track: AudioSource = tracks[next++]
                        launch {
                            player.prepare(track)
                            player.play()
                        }
                    }
                }
            }
            player.prepare(tracks[0])
            player.play()
            repeat(tracks.size - 1) { index: Int ->
                advanceTimeBy(300L)
                runCurrent()
                assertIs<PlayerState.Playing>(player.stateFlow.value, "track $index: state before the end, log ${engine.log}")
                requireNotNull(inner.listener).onCompleted()
                advanceTimeBy(150L)
                runCurrent()
            }
            advanceTimeBy(300L)
            runCurrent()

            assertEquals(tracks, inner.loadedSources, "tracks loaded out of order or twice")
            assertIs<PlayerState.Playing>(player.stateFlow.value)
            assertEquals(1, inner.maxConcurrentLoads, "loads overlapped")
            assertEquals(0, inner.releasesDuringLoad, "released under a load")
            collector.cancel()
            player.release()
        }

    @Test
    fun `a position collector that releases the player from inside a poll tick leaves it idle and silent`() =
        runTest(timeout = 30.seconds) {
            val engine = LoggingEngine(RecordingPlaybackEngine(duration = 1_000_000L))
            val inner: RecordingPlaybackEngine = engine.inner
            val player: AudioPlayer = createAudioPlayer(
                engine,
                AudioPlayerConfig(positionUpdateIntervalMs = 100L),
                StandardTestDispatcher(testScheduler),
            )
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                player.playbackPositionFlow.collect { position: Long -> if (position >= 500L) player.release() }
            }
            player.prepare(first)
            player.play()
            inner.position = 600L
            advanceTimeBy(100L)
            runCurrent()

            assertEquals(PlayerState.Idle, player.stateFlow.value)
            assertEquals(1, inner.releaseCount, "engine releases")
            val reads: Int = engine.positionReads
            advanceTimeBy(5.seconds)
            runCurrent()
            assertEquals(reads, engine.positionReads, "polling went on after the collector released the player")
            assertEquals(PlayerState.Idle, player.stateFlow.value)
        }

    @Test
    fun `an engine that reports a cancelled load as an ordinary failure never fails the player after an unload or a newer prepare`() =
        runTest(timeout = 30.seconds) {
            val inner = RecordingPlaybackEngine().apply {
                loadDelayMs = 1_000L
                failureWhenCancelled = IllegalStateException("released while loading")
            }
            val player: AudioPlayer = createAudioPlayer(inner, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))

            val unloaded: Job = launch { player.prepare(first) }
            runCurrent()
            player.unload()
            runCurrent()
            unloaded.join()
            assertEquals(PlayerState.Idle, player.stateFlow.value, "unload of a loading source")

            val superseded: Job = launch { player.prepare(first) }
            runCurrent()
            val winner: Job = launch { player.prepare(second) }
            runCurrent()
            advanceTimeBy(1_100L)
            runCurrent()
            superseded.join()
            winner.join()
            assertIs<PlayerState.Ready>(player.stateFlow.value, "the superseded load's failure overwrote the winner")

            val cancelled: Job = launch { player.prepare(third) }
            runCurrent()
            cancelled.cancel()
            cancelled.join()
            assertEquals(PlayerState.Idle, player.stateFlow.value, "a cancelled caller is not a failure")
            assertEquals(0, inner.releasesDuringLoad)
            player.release()
        }

    // --- A leaked screen reference calling a released player ---

    @Test
    fun `a released player ignores every call a leaked screen makes afterwards`() =
        runTest(timeout = 30.seconds) {
            val engine = RecordingPlaybackEngine()
            val player: AudioPlayer = createAudioPlayer(
                engine,
                AudioPlayerConfig(positionUpdateIntervalMs = 100L),
                StandardTestDispatcher(testScheduler),
            )
            player.prepare(first)
            player.play()
            player.release()
            val started: Int = engine.started
            val paused: Int = engine.paused
            val releases: Int = engine.releaseCount

            repeat(CYCLES) {
                player.play()
                player.pause()
                player.stop()
                player.replay()
                player.seekTo(5L)
                player.seekForward(5L)
                player.seekBackward(5L)
                player.setPlaybackSpeed(2.0f)
                player.unload()
                player.release()
                player.prepare(second)
                advanceTimeBy(500L)
            }
            runCurrent()

            assertEquals(started, engine.started, "play() reached the engine after release")
            assertEquals(paused, engine.paused, "pause() reached the engine after release")
            assertEquals(releases, engine.releaseCount, "the engine was released again")
            assertEquals(listOf(first), engine.loadedSources, "a released player loaded another source")
            assertTrue(engine.seekTargets.isEmpty(), "a seek reached the engine after release: ${engine.seekTargets}")
            val state: PlayerState = player.stateFlow.value
            assertTrue(
                state is PlayerState.Idle || (state is PlayerState.Error && state.cause is AudioPlayerReleasedException),
                "state after a leaked prepare: $state",
            )
        }

    private companion object {
        const val CYCLES: Int = 2
    }
}
