package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Hazards a screen-scoped or lifecycle-driven player meets: it is built and released again and again
 * (rotation), a load is cancelled and replaced while an unload races it from another thread,
 * a collector reacts to the end of playback by releasing the very player that reported it,
 * foreground and background switches pause and resume in quick succession, and the engine reports
 * from a thread of its own after the player let go of the source.
 *
 * Every wait on real threads is bounded in real time.
 */
@OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class)
class AudioPlayerAdversarialTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/clip.mp3")
    private val other: AudioSource = AudioSource.Remote("https://example.test/other.mp3")

    // --- Rotation: a new player per screen instance ---

    /** Counts reads of the playhead, so a poll that outlives its player is visible. */
    private class CountingEngine(private val delegate: RecordingPlaybackEngine) : PlaybackEngine by delegate {
        var positionReads: Int = 0
        override fun positionMs(): Long {
            positionReads++
            return delegate.positionMs()
        }
    }

    @Test
    fun `a player recreated while loading and while playing frees every engine once and polls no more`() =
        runTest(timeout = 60.seconds) {
            val engines: MutableList<RecordingPlaybackEngine> = mutableListOf()
            val readsAtRelease: MutableList<Int> = mutableListOf()
            val counting: MutableList<CountingEngine> = mutableListOf()

            repeat(CYCLES) { cycle: Int ->
                val engine = RecordingPlaybackEngine().apply { loadDelayMs = 1_000L }
                val wrapped = CountingEngine(engine)
                engines += engine
                counting += wrapped
                val player: AudioPlayer = createAudioPlayer(
                    engine = wrapped,
                    config = AudioPlayerConfig(positionUpdateIntervalMs = 100L),
                    coroutineContext = StandardTestDispatcher(testScheduler),
                )
                val preparing: Job = launch { player.prepare(source) }
                runCurrent()
                if (cycle % 2 == 0) {
                    // Rotated while the load is still in flight.
                    assertEquals(1, engine.activeLoads, "cycle $cycle: the load must be running")
                } else {
                    // Rotated while playing.
                    advanceTimeBy(1_000L)
                    runCurrent()
                    assertIs<PlayerState.Ready>(player.stateFlow.value, "cycle $cycle")
                    player.play()
                    val readsAfterPlay: Int = wrapped.positionReads
                    advanceTimeBy(250L)
                    runCurrent()
                    // Without this, "no reads after release" would also hold for a poll that never ran.
                    assertTrue(
                        wrapped.positionReads >= readsAfterPlay + 2,
                        "cycle $cycle: the poll did not run while playing (reads $readsAfterPlay -> ${wrapped.positionReads})",
                    )
                }
                player.release()
                runCurrent()
                preparing.join()
                readsAtRelease += wrapped.positionReads

                assertEquals(1, engine.releaseCount, "cycle $cycle: engine releases")
                assertEquals(0, engine.activeLoads, "cycle $cycle: loads still running")
                assertEquals(0, engine.releasesDuringLoad, "cycle $cycle: released under a load")
                assertNull(engine.listener, "cycle $cycle: the listener is still attached")
                assertEquals(PlayerState.Idle, player.stateFlow.value, "cycle $cycle")
            }

            advanceTimeBy(10.seconds)
            runCurrent()

            engines.forEachIndexed { index: Int, engine: RecordingPlaybackEngine ->
                assertEquals(1, engine.releaseCount, "engine $index: releases after the long wait")
                assertEquals(0, engine.activeLoads, "engine $index: loads after the long wait")
                assertEquals(
                    readsAtRelease[index],
                    counting[index].positionReads,
                    "engine $index: position reads continued after release",
                )
            }
        }

    // --- Re-entrancy: releasing from inside a state collector ---

    @Test
    fun `a collector that releases the player when it sees Completed frees the engine once`() =
        runTest(timeout = 30.seconds) {
            val engine = RecordingPlaybackEngine()
            val player: AudioPlayer = createAudioPlayer(
                engine = engine,
                config = AudioPlayerConfig(positionUpdateIntervalMs = 100L),
                coroutineContext = StandardTestDispatcher(testScheduler),
            )
            val seen: MutableList<PlayerState> = mutableListOf()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                player.stateFlow.collect { state: PlayerState ->
                    seen += state
                    if (state is PlayerState.Completed) player.release()
                }
            }
            player.prepare(source)
            player.play()

            requireNotNull(engine.listener).onCompleted()
            runCurrent()

            assertEquals(1, engine.releaseCount, "engine releases; states seen: $seen")
            assertEquals(PlayerState.Idle, player.stateFlow.value)
            assertEquals(0L, player.playbackPositionFlow.value)
            assertNull(engine.listener)
            // And nothing keeps polling a player that released itself.
            engine.position = 5_000L
            advanceTimeBy(5.seconds)
            assertEquals(PlayerState.Idle, player.stateFlow.value)
            assertEquals(1, engine.releaseCount)
        }

    @Test
    fun `a collector on another thread releasing on Completed never deadlocks or double frees`() =
        runTest(timeout = 120.seconds) {
            withContext(Dispatchers.Default) {
                repeat(REENTRANT_ITERATIONS) { iteration: Int ->
                    val engine = AtomicEngine()
                    val player: AudioPlayer = createAudioPlayer(
                        engine = engine,
                        config = AudioPlayerConfig(positionUpdateIntervalMs = 1L),
                        coroutineContext = Dispatchers.Default,
                    )
                    val collector: Job = launch(Dispatchers.Default) {
                        player.stateFlow.collect { state: PlayerState ->
                            if (state is PlayerState.Completed) player.release()
                        }
                    }
                    withTimeout(5.seconds) {
                        player.prepare(source)
                        player.play()
                        launch(Dispatchers.Default) { engine.reportCompleted() }.join()
                        while (engine.releases.load() == 0) delay(1L)
                    }
                    delay(5L)
                    collector.cancel()

                    assertEquals(1, engine.releases.load(), "iteration $iteration: engine releases")
                    assertEquals(0, engine.overlappingCalls.load(), "iteration $iteration: overlapping calls")
                    assertEquals(PlayerState.Idle, player.stateFlow.value, "iteration $iteration")
                }
            }
        }

    // --- Late engine callbacks ---

    @Test
    fun `engine callbacks in flight while the player unloads or releases never leave Completed or Error behind`() =
        runTest(timeout = 120.seconds) {
            withContext(Dispatchers.Default) {
                withTimeout(100.seconds) {
                    repeat(LATE_ITERATIONS) { iteration: Int ->
                        val seed: Int = LATE_SEED + iteration
                        val random = Random(seed)
                        for (release in listOf(false, true)) {
                            val engine = AtomicEngine()
                            val player: AudioPlayer = createAudioPlayer(
                                engine = engine,
                                config = AudioPlayerConfig(positionUpdateIntervalMs = 1L),
                                coroutineContext = Dispatchers.Default,
                            )
                            player.prepare(source)
                            player.play()
                            // The platform's listener reference as it stood before the player let go of it.
                            val stale: PlaybackEngineListener = requireNotNull(engine.currentListener())
                            val ready = AtomicInt(0)
                            val go = AtomicBoolean(false)
                            val callbackFirst: Int = random.nextInt(0, 3)
                            val unloadFirst: Int = random.nextInt(0, 3)
                            val failFirst: Boolean = random.nextBoolean()
                            val callbacks: Job = launch(Dispatchers.Default) {
                                ready.incrementAndFetch()
                                while (!go.load()) yield()
                                repeat(callbackFirst) { yield() }
                                if (failFirst) {
                                    stale.onFailed(IllegalStateException("late $seed"))
                                    stale.onCompleted()
                                } else {
                                    stale.onCompleted()
                                    stale.onFailed(IllegalStateException("late $seed"))
                                }
                            }
                            val ending: Job = launch(Dispatchers.Default) {
                                ready.incrementAndFetch()
                                while (!go.load()) yield()
                                repeat(unloadFirst) { yield() }
                                if (release) player.release() else player.unload()
                            }
                            while (ready.load() < 2) yield()
                            go.store(true)
                            withTimeout(10.seconds) { listOf(callbacks, ending).joinAll() }

                            // Taking the lock drains every callback that was handed to a thread still holding it.
                            player.seekTo(0L)
                            val label = "seed $seed ${if (release) "release" else "unload"}"
                            assertEquals(PlayerState.Idle, player.stateFlow.value, "$label: state")
                            assertEquals(0L, player.playbackPositionFlow.value, "$label: position")

                            if (!release) {
                                // The next source is not touched by what the previous one left in flight.
                                launch(Dispatchers.Default) {
                                    stale.onCompleted()
                                    stale.onFailed(IllegalStateException("after unload $seed"))
                                }.join()
                                player.seekTo(0L)
                                assertEquals(PlayerState.Idle, player.stateFlow.value, "$label: after the unload")
                                withTimeout(5.seconds) { player.prepare(other) }
                                assertIs<PlayerState.Ready>(player.stateFlow.value, "$label: next source")
                                player.release()
                            }
                            launch(Dispatchers.Default) {
                                stale.onCompleted()
                                stale.onFailed(IllegalStateException("after release $seed"))
                                engine.currentListener()?.onCompleted()
                            }.join()
                            player.seekTo(0L)
                            assertEquals(PlayerState.Idle, player.stateFlow.value, "$label: after release")
                            assertEquals(0, engine.overlappingCalls.load(), "$label: overlapping calls")
                        }
                    }
                }
            }
        }

    /**
     * A thread-safe engine. Loads take a few real milliseconds and unwind through a non-cancellable
     * step like a native handle freeing itself; it counts loads in flight, releases under a load, and
     * calls that overlapped another synchronous call.
     */
    private class AtomicEngine(
        private val duration: Long = 10_000L,
    ) : PlaybackEngine {
        private val listener: AtomicReference<PlaybackEngineListener?> = AtomicReference(null)
        private val position: AtomicLong = AtomicLong(0L)
        private val inCall: AtomicInt = AtomicInt(0)

        val activeLoads: AtomicInt = AtomicInt(0)
        val maxConcurrentLoads: AtomicInt = AtomicInt(0)
        val releasesDuringLoad: AtomicInt = AtomicInt(0)
        val releases: AtomicInt = AtomicInt(0)
        val overlappingCalls: AtomicInt = AtomicInt(0)
        val playing: AtomicBoolean = AtomicBoolean(false)

        fun currentListener(): PlaybackEngineListener? = listener.load()

        fun reportCompleted() {
            listener.load()?.onCompleted()
        }

        override fun setListener(listener: PlaybackEngineListener?) {
            this.listener.store(listener)
        }

        override suspend fun load(source: AudioSource) {
            val now: Int = activeLoads.incrementAndFetch()
            while (true) {
                val max: Int = maxConcurrentLoads.load()
                if (now <= max || maxConcurrentLoads.compareAndSet(max, now)) break
            }
            try {
                delay(1.milliseconds)
                position.store(0L)
            } finally {
                withContext(NonCancellable) { yield() }
                activeLoads.decrementAndFetch()
            }
        }

        override fun start() = call { playing.store(true) }

        override fun pause() = call { playing.store(false) }

        override fun seekTo(positionMs: Long) = call { position.store(positionMs) }

        override fun setSpeed(speed: Float) = call { }
        override fun setVolume(volume: Float) = call { }
        override fun setLooping(looping: Boolean) = call { }

        override fun durationMs(): Long = duration

        override fun positionMs(): Long {
            var result = 0L
            call {
                result = position.incrementAndFetch() % duration
            }
            return result
        }

        override fun release() = call {
            if (activeLoads.load() > 0) releasesDuringLoad.incrementAndFetch()
            releases.incrementAndFetch()
            playing.store(false)
        }

        private inline fun call(block: () -> Unit) {
            if (inCall.incrementAndFetch() > 1) overlappingCalls.incrementAndFetch()
            try {
                block()
            } finally {
                inCall.decrementAndFetch()
            }
        }
    }

    private companion object {
        const val CYCLES: Int = 2
        const val REENTRANT_ITERATIONS: Int = 1
        const val LATE_ITERATIONS: Int = 1
        const val LATE_SEED: Int = 0x1A7E
    }
}
