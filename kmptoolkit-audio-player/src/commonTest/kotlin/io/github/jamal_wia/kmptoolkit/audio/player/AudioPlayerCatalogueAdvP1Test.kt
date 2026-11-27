package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P, round 1, character `catalogue` (ticket 7.0.0 robustness competition): the PLAN 6.6 attack list for the audio
 * player state machine, one test per catalogue entry, driven through `RecordingPlaybackEngine` and small hostile
 * wrappers around it. Virtual time only; the sentence each test checks is named in its comment.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerCatalogueAdvP1Test {

    private val track: AudioSource = AudioSource.Remote("https://example.test/a.mp3")
    private val other: AudioSource = AudioSource.File("/music/b.mp3")

    private fun TestScope.newPlayer(
        engine: PlaybackEngine,
        timeout: Duration = Duration.INFINITE,
    ): AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = timeout), StandardTestDispatcher(testScheduler))

    /** Wraps an engine and throws [cause] from the methods named in [failing], after the real work (G1 matrix). */
    private class SwitchEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        val cause: IllegalStateException = IllegalStateException("injected engine failure")
        val failing: MutableSet<String> = mutableSetOf()

        private fun gate(name: String) {
            if (name in failing) throw cause
        }

        override fun start() {
            inner.start()
            gate("start")
        }

        override fun pause() {
            inner.pause()
            gate("pause")
        }

        override fun seekTo(positionMs: Long) {
            inner.seekTo(positionMs)
            gate("seekTo")
        }

        override fun setSpeed(speed: Float) {
            inner.setSpeed(speed)
            gate("setSpeed")
        }

        override fun setVolume(volume: Float) {
            inner.setVolume(volume)
            gate("setVolume")
        }

        override fun setLooping(looping: Boolean) {
            inner.setLooping(looping)
            gate("setLooping")
        }

        override fun durationMs(): Long {
            gate("durationMs")
            return inner.durationMs()
        }

        override fun positionMs(): Long {
            gate("positionMs")
            return inner.positionMs()
        }
    }

    /** Runs a hook inside the engine's own `release`, `seekTo` or `dispose`, like a platform that reports from there. */
    private class HookEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var onRelease: (() -> Unit)? = null
        var onSeek: ((Long) -> Unit)? = null

        override fun release() {
            inner.release()
            onRelease?.invoke()
        }

        override fun seekTo(positionMs: Long) {
            inner.seekTo(positionMs)
            onSeek?.invoke(positionMs)
        }
    }

    private suspend fun TestScope.reach(player: AudioPlayer, engine: RecordingPlaybackEngine, target: String) {
        when (target) {
            "Ready" -> player.prepare(track)
            "Playing" -> { player.prepare(track); player.play() }
            "Paused" -> { player.prepare(track); player.play(); player.pause() }
            "Completed" -> {
                player.prepare(track)
                player.play()
                engine.position = engine.duration
                engine.listener?.onCompleted()
            }
            else -> error(target)
        }
        runCurrent()
    }

    // ---- 1. G1: a throwing engine call at every state, from every player operation ---------------------------------

    /**
     * `PlaybackEngine` contract: "If a method throws anyway, the player settles instead of wedging". Whatever engine
     * method throws, under whatever state, from whatever transport or settings call: the caller sees the engine's own
     * exception (never another type), and the player is not wedged afterwards (the lock is free, `unload` and a fresh
     * `prepare` still work).
     */
    @Test
    fun `a throwing engine method never wedges the player at any state`() {
        val methods: List<String> = listOf("start", "pause", "seekTo", "setSpeed", "setVolume", "setLooping", "durationMs", "positionMs")
        val ops: List<String> = listOf("play", "pause", "stop", "seek", "fwd", "back", "replay", "speed", "volume", "mute", "repeat", "unload")
        val problems: MutableList<String> = mutableListOf()
        var threwEngineException = 0
        for (state: String in listOf("Ready", "Playing", "Paused", "Completed")) for (method: String in methods) for (op: String in ops) {
            runTest {
                val inner = RecordingPlaybackEngine(duration = 10_000L)
                val engine = SwitchEngine(inner)
                val player: AudioPlayer = newPlayer(engine)
                try {
                    reach(player, inner, state)
                    engine.failing += method
                    val label = "$state/$method/$op"
                    try {
                        when (op) {
                            "play" -> player.play()
                            "pause" -> player.pause()
                            "stop" -> player.stop()
                            "seek" -> player.seekTo(3_000L)
                            "fwd" -> player.seekForward(1_000L)
                            "back" -> player.seekBackward(1_000L)
                            "replay" -> player.replay()
                            "speed" -> player.setPlaybackSpeed(2f)
                            "volume" -> player.setVolume(0.5f)
                            "mute" -> player.setMuted(true)
                            "repeat" -> player.setRepeatMode(RepeatMode.One)
                            "unload" -> player.unload()
                        }
                    } catch (thrown: Throwable) {
                        if (thrown === engine.cause) threwEngineException++ else problems += "$label: threw $thrown instead of the engine's exception"
                    }
                    engine.failing.clear()
                    runCurrent()
                    if (player.stateFlow.value is PlayerState.Preparing) problems += "$label: left in Preparing"
                    try {
                        player.unload()
                        if (player.stateFlow.value != PlayerState.Idle) problems += "$label: unload left ${player.stateFlow.value}"
                        player.prepare(other)
                        if (player.stateFlow.value !is PlayerState.Ready) problems += "$label: prepare after the throw gave ${player.stateFlow.value}"
                    } catch (wedged: Throwable) {
                        problems += "$label: recovery threw $wedged"
                    }
                } finally {
                    player.release()
                }
            }
        }
        assertEquals(emptyList<String>(), problems, "G1 matrix:\n" + problems.joinToString("\n"))
        assertTrue(threwEngineException > 20, "control: the matrix must actually surface engine exceptions, saw $threwEngineException")
    }

    /**
     * `PlaybackEngine` contract: "a throwing position or completion read ends in PlayerState.Error". A completion whose
     * handling reads or drives an engine that throws never throws into the reporting thread, and a state it leaves is
     * either coherent or `Error(that very throwable)`.
     */
    @Test
    fun `a completion handled by a throwing engine settles and never throws at the reporter`() {
        val methods: List<String> = listOf("start", "seekTo", "setSpeed", "durationMs", "positionMs")
        var errors = 0
        val problems: MutableList<String> = mutableListOf()
        for (mode: RepeatMode in RepeatMode.entries) for (state: String in listOf("Playing", "Paused")) for (method: String in methods) {
            runTest {
                val inner = RecordingPlaybackEngine(duration = 10_000L)
                val engine = SwitchEngine(inner)
                val player: AudioPlayer = newPlayer(engine)
                try {
                    player.setRepeatMode(mode)
                    reach(player, inner, state)
                    engine.failing += method
                    inner.position = inner.duration
                    try {
                        inner.listener?.onCompleted()
                    } catch (thrown: Throwable) {
                        problems += "$mode/$state/$method: the reporter got $thrown"
                    }
                    runCurrent()
                    val settled: PlayerState = player.stateFlow.value
                    when (settled) {
                        is PlayerState.Error -> {
                            errors++
                            if (settled.cause !== engine.cause) problems += "$mode/$state/$method: Error holds ${settled.cause}"
                        }
                        is PlayerState.Preparing, PlayerState.Idle -> problems += "$mode/$state/$method: settled on $settled"
                        else -> Unit
                    }
                } finally {
                    engine.failing.clear()
                    player.release()
                }
            }
        }
        assertEquals(emptyList<String>(), problems, "completion with a throwing engine:\n" + problems.joinToString("\n"))
        assertTrue(errors > 0, "control: at least one combination must end in Error")
    }

    /**
     * `AudioPlayer.release` KDoc: "If the engine throws, the player still ends Idle and the engine is disposed, then it
     * rethrows"; `PlaybackEngine.dispose`: "exactly once". `release`, `dispose` and `setListener` all throwing in one
     * teardown still end Idle, dispose once, and a second `release()` is silent.
     */
    @Test
    fun `release with a throwing release dispose and listener detach still ends idle and disposed once`() = runTest {
        val inner = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(inner)
        player.prepare(track)
        player.play()
        inner.releaseFailure = IllegalStateException("release failed")
        inner.disposeFailure = IllegalStateException("dispose failed")

        assertFailsWith<IllegalStateException> { player.release() }

        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(0L, player.playbackPositionFlow.value)
        assertEquals(1, inner.disposeCount, "disposed once even though release threw first")
        assertEquals(listOf("release", "dispose"), inner.freeLog)
        assertNull(inner.listener, "the listener was detached before the engine was freed")
        player.release()
        player.close()
        assertEquals(1, inner.disposeCount, "a second release is silent and does not dispose again")
        assertEquals(1, inner.releaseCount)
    }

    /**
     * `PlaybackEngine` contract (`unload`): "unload() leaves it Idle, then rethrows", and the next `prepare` must still work: a
     * release that threw during the deferred free of an abandoned load is swallowed (nobody receives it), dispose still runs
     * once and last, and an unload before it leaves the next prepare usable.
     */
    @Test
    fun `a release that throws inside the deferred free neither wedges the next prepare nor skips dispose`() = runTest {
        val inner = RecordingPlaybackEngine().apply {
            loadDelayMs = 1_000L
            unwindDelayMs = 400L
        }
        val player: AudioPlayer = newPlayer(inner)
        val loading: Job = launch { player.prepare(track) }
        runCurrent()
        inner.releaseFailure = IllegalStateException("release failed while deferred")

        player.unload() // deferred: the load is still unwinding
        player.release() // deferred behind it, with dispose
        advanceTimeBy(1_500L)
        runCurrent()
        loading.join()

        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(listOf("release", "release", "dispose"), inner.freeLog, "both releases ran, dispose last, despite the throws")
        assertEquals(1, inner.disposeCount)
        assertEquals(0, inner.releasesDuringLoad)
    }

    /**
     * `AudioPlayer.prepare` KDoc: "prepare never throws on failure". A `release` that throws while the player frees the
     * replaced source ends in `Error(that throwable)` and returns normally; the source after it prepares again.
     */
    @Test
    fun `an engine whose release throws while a source is replaced gives Error and the next prepare works`() = runTest {
        val inner = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(inner)
        player.prepare(track)
        val failure = IllegalStateException("cannot drop the old source")
        inner.releaseFailure = failure

        player.prepare(other)

        assertEquals(PlayerState.Error(failure), player.stateFlow.value)
        assertFalse(inner.loadedSources.contains(other), "the new source never reached an engine that could not drop the old one")
        inner.releaseFailure = null
        player.prepare(other)
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        player.release()
    }

    // ---- 2. G2: late reports across unload and prepare --------------------------------------------------------------

    /**
     * PLAN 5.3 G2 / `PlaybackEngine`: "The listener may be called ... from inside one of these calls". A completion, a
     * failure and a stall the old source reports from inside `engine.release()` (made while the player frees it to load the
     * next one) must not reach the next source: it reaches `Ready` clean, and a report made after it still gets through.
     */
    @Test
    fun `reports made from inside the release of a replaced source do not reach the next source`() = runTest {
        val inner = RecordingPlaybackEngine()
        val engine = HookEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(track)
        player.play()
        inner.setBuffering(true)
        assertTrue(player.isBufferingFlow.value, "control: the stall of the first source is published")
        var hooked = 0
        engine.onRelease = {
            hooked++
            inner.listener?.onCompleted()
            inner.listener?.onFailed(IllegalStateException("old source failed"))
            inner.listener?.onBufferingChanged(true)
        }

        player.prepare(other)
        runCurrent()

        assertTrue(hooked >= 1, "control: the hook ran")
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        assertFalse(player.isBufferingFlow.value, "the old source's stall is not the new source's")
        engine.onRelease = null
        inner.setBuffering(true)
        assertTrue(player.isBufferingFlow.value, "control: a report of the new source is published")
        player.release()
    }

    /**
     * Same, on the two other teardown paths: `unload` and the free after a timed-out load. The late reports leave `Idle` /
     * `Error(timeout)` alone and the stall flag false.
     */
    @Test
    fun `reports made from inside unload and a timed-out free leave the settled state alone`() = runTest {
        val inner = RecordingPlaybackEngine()
        val engine = HookEngine(inner)
        val player: AudioPlayer = newPlayer(engine, timeout = 1_000.milliseconds)
        player.prepare(track)
        player.play()
        engine.onRelease = {
            inner.listener?.onCompleted()
            inner.listener?.onBufferingChanged(true)
        }

        player.unload()
        runCurrent()
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertFalse(player.isBufferingFlow.value)

        inner.loadDelayMs = 5_000L
        val loading: Job = launch { player.prepare(track) }
        runCurrent()
        advanceTimeBy(1_100L)
        runCurrent()
        loading.join()

        val settled: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Error>(settled)
        assertIs<AudioPlayerLoadTimeoutException>(settled.cause)
        assertFalse(player.isBufferingFlow.value, "a stall reported from inside the timed-out free is stale")
        player.release()
    }

    // ---- 3. A seek racing the end -----------------------------------------------------------------------------------

    /**
     * `PlaybackEngine` contract: "A completion describes the playhead when it was reported ... When the player drops a stale
     * completion while playing it calls start again". A completion reported from inside a seek that does not land on the end
     * is dropped; one reported from inside a seek that lands on the end counts. Paused stays paused.
     */
    @Test
    fun `a completion reported inside a seek is stale unless the seek lands on the end`() = runTest {
        data class Case(val mode: RepeatMode, val paused: Boolean, val target: Long)

        val cases: List<Case> = listOf(
            Case(RepeatMode.Off, paused = false, target = 2_000L),
            Case(RepeatMode.Off, paused = false, target = 10_000L),
            Case(RepeatMode.One, paused = false, target = 2_000L),
            Case(RepeatMode.One, paused = false, target = 10_000L),
            Case(RepeatMode.Off, paused = true, target = 2_000L),
        )
        for (case: Case in cases) {
            val inner = RecordingPlaybackEngine(duration = 10_000L)
            val engine = HookEngine(inner)
            val player: AudioPlayer = newPlayer(engine)
            player.setRepeatMode(case.mode)
            player.prepare(track)
            player.play()
            if (case.paused) player.pause()
            val startsBefore: Int = inner.started
            val seeksBefore: Int = inner.seekTargets.size
            var fired = 0
            engine.onSeek = { fired++; engine.onSeek = null; inner.listener?.onCompleted() }

            player.seekTo(case.target)
            runCurrent()
            val label = "$case"
            assertEquals(1, fired, "control: the completion was reported from inside the seek ($label)")
            val state: PlayerState = player.stateFlow.value
            when {
                case.target < 10_000L && !case.paused ->
                    assertEquals(PlayerState.Playing(10_000L, case.target), state, "stale completion dropped ($label)")
                case.target < 10_000L && case.paused ->
                    assertEquals(PlayerState.Paused(10_000L, case.target), state, "a paused player stays paused ($label)")
                case.mode == RepeatMode.Off -> assertEquals(PlayerState.Completed(10_000L), state, "a completion at the end counts ($label)")
                else -> assertEquals(PlayerState.Playing(10_000L, 0L), state, "under One the end restarts ($label)")
            }
            if (case.target < 10_000L && !case.paused) {
                assertEquals(startsBefore + 1, inner.started, "a stale completion while playing asserts start again ($label)")
                assertEquals(seeksBefore + 1, inner.seekTargets.size, "no rewind of a stale completion ($label)")
            }
            if (case.paused) assertEquals(startsBefore, inner.started, "a paused player is not started by a stale completion ($label)")
            player.release()
        }
    }

    // ---- 4. Repeat toggled at the end -------------------------------------------------------------------------------

    /**
     * `AudioPlayer.setRepeatMode` KDoc: "Under RepeatMode.One the state never becomes Completed." The mode toggled to One
     * just before the platform posts the end: Playing restarts, Paused is rewound and stays paused, Ready has nothing to
     * restart. Toggled after the end it leaves Completed alone and a later `play` starts over.
     */
    @Test
    fun `repeat toggled around the end never leaves Completed under One and never starts a paused player`() = runTest {
        // Playing, mode switched to One, then the end arrives
        run {
            val inner = RecordingPlaybackEngine(duration = 10_000L)
            val player: AudioPlayer = newPlayer(inner)
            player.prepare(track)
            player.play()
            player.setRepeatMode(RepeatMode.One)
            inner.position = 10_000L
            inner.listener?.onCompleted()
            runCurrent()
            assertEquals(PlayerState.Playing(10_000L, 0L), player.stateFlow.value)
            assertEquals(0L, inner.seekTargets.last())
            assertEquals(2, inner.started)
            assertEquals(0L, player.playbackPositionFlow.value)
            player.release()
        }
        // Paused, mode One, end arrives
        run {
            val inner = RecordingPlaybackEngine(duration = 10_000L)
            val player: AudioPlayer = newPlayer(inner)
            player.prepare(track)
            player.play()
            player.pause()
            player.setRepeatMode(RepeatMode.One)
            val started: Int = inner.started
            inner.listener?.onCompleted()
            runCurrent()
            assertEquals(PlayerState.Paused(10_000L, 0L), player.stateFlow.value)
            assertEquals(started, inner.started, "a paused player is not restarted")
            player.release()
        }
        // Ready, mode One, end arrives: nothing to restart
        run {
            val inner = RecordingPlaybackEngine(duration = 10_000L)
            val player: AudioPlayer = newPlayer(inner)
            player.prepare(track)
            player.setRepeatMode(RepeatMode.One)
            inner.listener?.onCompleted()
            runCurrent()
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
            player.release()
        }
        // The end arrives, then the mode is toggled
        run {
            val inner = RecordingPlaybackEngine(duration = 10_000L)
            val player: AudioPlayer = newPlayer(inner)
            player.prepare(track)
            player.play()
            inner.position = 10_000L
            inner.listener?.onCompleted()
            assertEquals(PlayerState.Completed(10_000L), player.stateFlow.value)
            player.setRepeatMode(RepeatMode.One)
            assertEquals(PlayerState.Completed(10_000L), player.stateFlow.value, "toggling does not unwind a completion")
            assertTrue(inner.appliedLooping)
            player.play()
            assertEquals(PlayerState.Playing(10_000L, 0L), player.stateFlow.value)
            player.release()
        }
    }

    // ---- 5. A stall flapping across a new source --------------------------------------------------------------------

    /**
     * `AudioPlayer.isBufferingFlow` KDoc: "reset to false on ... every new prepare. A stall reported while the source is still
     * loading is published when the load settles." A stall flapping across sources: a stall of the old source is cleared by
     * the new `prepare`, a stall of the new source reported during its load is published at `Ready`, and a stall that
     * clears during the load is not published.
     */
    @Test
    fun `a stall flapping across sources follows the source that reported it`() = runTest {
        val inner = RecordingPlaybackEngine().apply { loadDelayMs = 100L }
        val player: AudioPlayer = newPlayer(inner)
        val first: Job = launch { player.prepare(track) }
        advanceTimeBy(101L)
        runCurrent()
        first.join()
        player.play()
        inner.setBuffering(true)
        assertTrue(player.isBufferingFlow.value)

        val second: Job = launch { player.prepare(other) }
        runCurrent()
        assertEquals(PlayerState.Preparing, player.stateFlow.value)
        assertFalse(player.isBufferingFlow.value, "prepare clears the old stall at once")
        inner.setBuffering(true) // the new source stalls while loading
        assertFalse(player.isBufferingFlow.value, "held, not published, while Preparing")
        advanceTimeBy(101L)
        runCurrent()
        second.join()
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        assertTrue(player.isBufferingFlow.value, "published when the load settles")

        inner.setBuffering(false)
        assertFalse(player.isBufferingFlow.value)
        val third: Job = launch { player.prepare(track) }
        runCurrent()
        inner.setBuffering(true)
        inner.setBuffering(false) // cleared again before the load settles
        advanceTimeBy(101L)
        runCurrent()
        third.join()
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        assertFalse(player.isBufferingFlow.value, "a stall that ended during the load is not published")
        player.release()
    }

    /**
     * `AudioPlayer.isBufferingFlow` KDoc: "`false` whenever no source is loaded, and reset to `false` on Completed, Error,
     * unload, release". Stalls reported after those states describe nothing and leave the flag false.
     */
    @Test
    fun `a stall reported with nothing loaded or after the end never sticks`() = runTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val player: AudioPlayer = newPlayer(inner)
        inner.setBuffering(true)
        assertFalse(player.isBufferingFlow.value, "Idle")
        player.prepare(track)
        player.play()
        inner.setBuffering(true)
        inner.position = 10_000L
        inner.listener?.onCompleted()
        assertFalse(player.isBufferingFlow.value, "Completed resets the stall")
        inner.setBuffering(true)
        assertFalse(player.isBufferingFlow.value, "a stall after the end is ignored")
        player.play()
        inner.setBuffering(true)
        inner.listener?.onFailed(IllegalStateException("broke"))
        assertFalse(player.isBufferingFlow.value, "Error resets the stall")
        inner.setBuffering(true)
        assertFalse(player.isBufferingFlow.value, "a stall in Error is ignored")
        player.unload()
        inner.setBuffering(true)
        assertFalse(player.isBufferingFlow.value, "a stall after unload is ignored")
        player.release()
        assertFalse(player.isBufferingFlow.value)
    }

    // ---- 6. Timeout versus cancellation versus supersession --------------------------------------------------------

    /**
     * PLAN 2.6 (D5): `AudioPlayerLoadTimeoutException` is not a `CancellationException`, and a `CancellationException` the engine
     * throws on its own while nobody cancelled is a failure: `Error(that very instance)`, the call returns normally.
     */
    @Test
    fun `an engine's own cancellation is Error with the same instance and a timeout is not a cancellation`() = runTest {
        val timeout: Throwable = AudioPlayerLoadTimeoutException(1.seconds)
        assertFalse(timeout is CancellationException)
        val inner = RecordingPlaybackEngine().apply {
            loadDelayMs = 500L
            loadFailure = CancellationException("engine gave up")
        }
        val player: AudioPlayer = newPlayer(inner, timeout = 1_000.milliseconds)
        val call: Job = launch { player.prepare(track) }
        advanceTimeBy(501L)
        runCurrent()
        call.join()
        assertFalse(call.isCancelled, "the caller was not cancelled")
        val settled: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Error>(settled)
        assertSame(inner.loadFailure, settled.cause)
        player.release()
    }

    /**
     * PLAN 2.6 (D5): the load deadline and the engine's completion at the same virtual instant. Either outcome is allowed
     * (a source is not abandoned until the deadline has passed); neither may leave the player wedged, half-loaded or with the
     * engine in the wrong shape for the state.
     */
    @Test
    fun `a load finishing exactly at its deadline settles coherently`() = runTest {
        val inner = RecordingPlaybackEngine().apply { loadDelayMs = 1_000L }
        val player: AudioPlayer = newPlayer(inner, timeout = 1_000.milliseconds)
        val call: Job = launch { player.prepare(track) }
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()
        call.join()
        when (val settled: PlayerState = player.stateFlow.value) {
            is PlayerState.Ready -> assertEquals(0, inner.releaseCount, "a loaded source is not released")
            is PlayerState.Error -> {
                assertIs<AudioPlayerLoadTimeoutException>(settled.cause)
                assertEquals(1, inner.releaseCount, "a timed-out load leaves nothing loaded")
            }
            else -> error("settled on $settled")
        }
        inner.loadDelayMs = 0L
        player.prepare(other)
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "the player is not wedged")
        assertEquals(0, inner.releasesDuringLoad)
        player.release()
    }

    /**
     * PLAN 2.6 (D5) + `AudioPlayer.prepare` KDoc: the caller's cancellation and the deadline at the same instant. Exactly
     * one wins: cancelled and `Idle`, or returned normally with `Error(timeout)`. The engine is freed once either way.
     */
    @Test
    fun `caller cancellation and the deadline at one instant settle on exactly one outcome`() = runTest {
        val inner = RecordingPlaybackEngine().apply { loadDelayMs = 10_000L }
        val player: AudioPlayer = newPlayer(inner, timeout = 1_000.milliseconds)
        val call: Job = launch { player.prepare(track) }
        launch {
            kotlinx.coroutines.delay(1_000L)
            call.cancel()
        }
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()
        call.join()
        val settled: PlayerState = player.stateFlow.value
        if (call.isCancelled) {
            assertEquals(PlayerState.Idle, settled, "cancelled means Idle")
        } else {
            assertIs<PlayerState.Error>(settled)
            assertIs<AudioPlayerLoadTimeoutException>(settled.cause)
        }
        assertEquals(1, inner.releaseCount, "freed exactly once whichever won")
        assertEquals(0, inner.releasesDuringLoad)
        player.release()
    }

    /**
     * `AudioPlayer.prepare` KDoc ("only the most recent load writes state") + deadline: a second prepare arriving at the
     * very instant the first times out. The engine never runs two loads, and the last prepare's source ends `Ready`.
     */
    @Test
    fun `a prepare arriving at the instant the previous one times out wins`() = runTest {
        val inner = RecordingPlaybackEngine().apply { loadDelayMs = 5_000L }
        val player: AudioPlayer = newPlayer(inner, timeout = 1_000.milliseconds)
        val first: Job = launch { player.prepare(track) }
        runCurrent()
        advanceTimeBy(999L)
        inner.loadDelayMs = 50L
        val second: Job = launch { player.prepare(other) }
        advanceTimeBy(1L)
        runCurrent()
        advanceTimeBy(100L)
        runCurrent()
        first.join()
        second.join()
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        assertEquals(1, inner.maxConcurrentLoads, "never two loads on one engine")
        assertEquals(0, inner.releasesDuringLoad)
        assertEquals(other, inner.loadedSources.last())
        player.release()
    }

    // ---- 7. Speed ranges --------------------------------------------------------------------------------------------

    /**
     * `PlaybackEngine.supportedSpeedRange` KDoc: "A range with a NaN or negative bound, an infinite lower bound, no positive
     * rate (0f..0f), or an empty one, is an engine bug and makes createAudioPlayer throw IllegalArgumentException" and
     * `AudioPlayer.playbackSpeedRange`: "If the two ranges do not overlap, the range collapses to the single engine bound
     * nearest the configured range."
     */
    @Test
    fun `invalid engine speed ranges throw before the engine is wired and disjoint ones collapse`() {
        val invalid: List<ClosedFloatingPointRange<Float>> = listOf(
            Float.NaN..1f,
            0.5f..Float.NaN,
            -1f..2f,
            -Float.MIN_VALUE..2f,
            2f..1f,
            0f..0f,
            -0f..-0f,
            Float.POSITIVE_INFINITY..Float.POSITIVE_INFINITY,
            Float.NEGATIVE_INFINITY..2f,
        )
        for (range: ClosedFloatingPointRange<Float> in invalid) {
            val engine = RecordingPlaybackEngine(supportedSpeedRange = range)
            assertFailsWith<IllegalArgumentException>("range $range") { createAudioPlayer(engine) }
            assertNull(engine.listener, "range $range: the engine was wired before the range was rejected")
        }
        val valid: Map<ClosedFloatingPointRange<Float>, ClosedFloatingPointRange<Float>> = mapOf(
            4f..8f to 4f..4f,
            0.01f..0.1f to 0.1f..0.1f,
            0.5f..2f to 0.5f..2f,
            -0f..1f to 0.25f..1f,
            1f..Float.POSITIVE_INFINITY to 1f..3f,
            0f..Float.POSITIVE_INFINITY to 0.25f..3f,
            3f..3f to 3f..3f,
            3.5f..3.5f to 3.5f..3.5f,
        )
        for ((engineRange: ClosedFloatingPointRange<Float>, expected: ClosedFloatingPointRange<Float>) in valid) {
            val engine = RecordingPlaybackEngine(supportedSpeedRange = engineRange)
            val player: AudioPlayer = createAudioPlayer(engine)
            assertEquals(expected, player.playbackSpeedRange, "engine range $engineRange")
            val initial: Float = player.playbackSpeedFlow.value
            assertTrue(initial in player.playbackSpeedRange, "the initial rate $initial lies inside its own range")
            player.setPlaybackSpeed(100f)
            assertEquals(expected.endInclusive, player.playbackSpeedFlow.value)
            player.setPlaybackSpeed(Float.NEGATIVE_INFINITY)
            assertEquals(expected.start, player.playbackSpeedFlow.value)
            player.release()
        }
    }

    // ---- 8. NaN, -0f and infinities ---------------------------------------------------------------------------------

    /**
     * `AudioPlayer.setVolume` KDoc: "clamped into 0f..1f (Float.NaN is ignored, -0f becomes 0f)"; `setPlaybackSpeed`: "Infinities
     * clamp to the range ends. Float.NaN names no rate and is ignored". A bitwise-different zero is no second value: no emission,
     * and what reaches the engine is the positive zero.
     */
    @Test
    fun `NaN negative zero and infinities for volume and speed follow the documented clamps`() = runTest {
        val inner = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(inner)
        player.prepare(track)
        player.play()
        val pushes: Int = inner.volumePushes.size

        player.setVolume(Float.NaN)
        assertEquals(1f, player.volumeFlow.value)
        assertEquals(pushes, inner.volumePushes.size, "NaN reaches nobody")
        player.setVolume(Float.POSITIVE_INFINITY)
        assertEquals(1f, player.volumeFlow.value)
        player.setVolume(Float.NEGATIVE_INFINITY)
        assertEquals(0f.toRawBits(), player.volumeFlow.value.toRawBits())
        player.setVolume(-0f)
        assertEquals(0f.toRawBits(), player.volumeFlow.value.toRawBits(), "-0f became +0f")
        assertEquals(0f.toRawBits(), inner.appliedVolume.toRawBits(), "the engine got +0f")
        player.setMuted(true)
        player.setVolume(0.7f)
        assertEquals(0f.toRawBits(), inner.appliedVolume.toRawBits(), "muted stays silent at +0f")
        assertEquals(0.7f, player.volumeFlow.value)
        player.setMuted(false)
        assertEquals(0.7f, inner.appliedVolume)

        val range: ClosedFloatingPointRange<Float> = player.playbackSpeedRange
        player.setPlaybackSpeed(2f)
        player.setPlaybackSpeed(Float.NaN)
        assertEquals(2f, player.playbackSpeedFlow.value, "NaN keeps the rate")
        assertEquals(2f, inner.appliedSpeed)
        player.setPlaybackSpeed(Float.POSITIVE_INFINITY)
        assertEquals(range.endInclusive, player.playbackSpeedFlow.value)
        assertEquals(range.endInclusive, inner.appliedSpeed)
        player.setPlaybackSpeed(Float.NEGATIVE_INFINITY)
        assertEquals(range.start, player.playbackSpeedFlow.value)
        player.setPlaybackSpeed(-0f)
        assertEquals(range.start, player.playbackSpeedFlow.value)
        assertTrue(player.playbackSpeedFlow.value > 0f)
        player.release()
    }

    // ---- 9. Hostile engine: calling the player from inside load ----------------------------------------------------

    /**
     * `AudioPlayer.unload` KDoc: "A prepare still loading is abandoned — it returns without touching the state, which already
     * says Idle" and "One load at a time": an engine that calls `unload()` (then `release()`) from inside its own load ends
     * Idle, never runs two loads or a release under its own load, and the player still prepares afterwards (unload) or
     * answers with the released error (release).
     */
    @Test
    fun `an engine that unloads or releases the player from inside its own load leaves it settled`() = runTest {
        for (releasing: Boolean in listOf(false, true)) {
            val inner = RecordingPlaybackEngine()
            lateinit var player: AudioPlayer
            val hostile = object : PlaybackEngine by inner {
                var armed: Boolean = true
                override suspend fun load(source: AudioSource) {
                    inner.load(source)
                    if (armed) {
                        armed = false
                        if (releasing) player.release() else player.unload()
                    }
                }
            }
            player = newPlayer(hostile)
            player.prepare(track)
            runCurrent()
            assertEquals(PlayerState.Idle, player.stateFlow.value, "releasing=$releasing")
            assertEquals(0, inner.releasesDuringLoad, "nothing was freed under the running load (releasing=$releasing)")
            if (releasing) {
                player.prepare(other)
                val refused: PlayerState = player.stateFlow.value
                assertIs<PlayerState.Error>(refused)
                assertIs<AudioPlayerReleasedException>(refused.cause)
                assertEquals(1, inner.disposeCount)
                assertEquals(1, inner.releaseCount)
            } else {
                player.prepare(other)
                assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
                assertEquals(1, inner.maxConcurrentLoads)
                player.release()
                assertEquals(1, inner.disposeCount)
            }
        }
    }

    // ---- 10. Blank path (control for the throwing-release attack) ---------------------------------------------------

    /**
     * `AudioPlayer.prepare` KDoc: "A blank file path is refused. An AudioSource.File whose path is blank ends in
     * PlayerState.Error with an IllegalArgumentException, without reaching the platform."
     */
    @Test
    fun `a blank file path ends in an IllegalArgumentException and never reaches the engine load`() = runTest {
        for (path: String in listOf("", " ", "\t\n", "   ")) {
            val inner = RecordingPlaybackEngine()
            val player: AudioPlayer = newPlayer(inner)
            player.prepare(AudioSource.File(path))
            val settled: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(settled, "path '$path'")
            assertIs<IllegalArgumentException>(settled.cause)
            assertEquals(emptyList<AudioSource>(), inner.loadedSources, "the blank path never reached the engine")
            assertEquals(1, inner.releaseCount, "a failed load leaves nothing loaded")
            player.prepare(track)
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "the player recovers")
            player.release()
        }
    }
    // ---- 11. Own attacks: detach failure, pre-cancelled caller, supersession pile-up -----------------------------------

    /**
     * `AudioPlayer.release` KDoc: "If the engine throws, the player still ends Idle and the engine is disposed, then it
     * rethrows". A `setListener(null)` that throws (the first engine call of the teardown) must not skip the free or the
     * dispose.
     */
    @Test
    fun `a listener detach that throws still frees and disposes the engine`() = runTest {
        val inner = RecordingPlaybackEngine()
        val failure = IllegalStateException("detach failed")
        val hostile = object : PlaybackEngine by inner {
            var failDetach: Boolean = false
            override fun setListener(listener: PlaybackEngineListener?) {
                if (listener == null && failDetach) throw failure
                inner.setListener(listener)
            }
        }
        val player: AudioPlayer = newPlayer(hostile)
        player.prepare(track)
        player.play()
        hostile.failDetach = true

        val thrown: IllegalStateException = assertFailsWith<IllegalStateException> { player.release() }

        assertSame(failure, thrown)
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(listOf("release", "dispose"), inner.freeLog)
        player.release()
        assertEquals(1, inner.disposeCount)
    }

    /**
     * `AudioPlayer.prepare` KDoc: "If the calling coroutine is cancelled mid-load ... the state returns to Idle, and the
     * CancellationException propagates". A caller that is already cancelled when it calls prepare ends the same way, leaves
     * nothing loaded, and the player prepares normally afterwards.
     */
    @Test
    fun `a prepare called by an already cancelled caller ends Idle and cancelled`() = runTest {
        val inner = RecordingPlaybackEngine().apply { loadDelayMs = 100L }
        val player: AudioPlayer = newPlayer(inner)
        val call: Job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            kotlinx.coroutines.currentCoroutineContext()[Job]!!.cancel()
            player.prepare(track)
        }
        runCurrent()
        call.join()
        assertTrue(call.isCancelled)
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(0, inner.releasesDuringLoad)
        inner.loadDelayMs = 0L
        player.prepare(other)
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        player.release()
    }

    /**
     * `AudioPlayer` KDoc, "One load at a time ... Only the most recent load writes state": sixty prepares piled up on an engine
     * whose cancelled loads take time to unwind. One load runs at a time, nothing is freed under a running load, and the last
     * call's source is the one that ends `Ready`.
     */
    @Test
    fun `sixty piled up prepares leave the last source Ready and never overlap on the engine`() = runTest {
        val inner = RecordingPlaybackEngine().apply {
            loadDelayMs = 50L
            unwindDelayMs = 7L
        }
        val player: AudioPlayer = newPlayer(inner)
        val sources: List<AudioSource> = (0 until 60).map { AudioSource.File("/music/$it.mp3") }
        val calls: List<Job> = sources.map { source: AudioSource -> launch { player.prepare(source) } }
        advanceTimeBy(10_000L)
        runCurrent()
        calls.forEach { it.join() }
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        assertEquals(sources.last(), inner.loadedSources.last())
        assertEquals(1, inner.maxConcurrentLoads)
        assertEquals(0, inner.releasesDuringLoad)
        assertEquals(0, inner.activeLoads)
        player.release()
        assertEquals(1, inner.disposeCount)
    }
    /**
     * `AudioPlayer.prepare` KDoc: "A caller that wants a shorter deadline for one call can still wrap it, for example in
     * withTimeoutOrNull(10.seconds); cancellation returns the player to Idle", and "Duration.INFINITE disables the bound": a
     * load that takes a virtual day is not timed out by the player, and a caller's shorter wrapper wins over a longer
     * `loadTimeout`.
     */
    @Test
    fun `an infinite load timeout starts no timer and a caller's shorter deadline still wins`() = runTest {
        val slow = RecordingPlaybackEngine().apply { loadDelayMs = 24L * 60L * 60L * 1_000L }
        val unbounded: AudioPlayer = newPlayer(slow, timeout = Duration.INFINITE)
        val loading: Job = launch { unbounded.prepare(track) }
        runCurrent()
        advanceTimeBy(23L * 60L * 60L * 1_000L)
        runCurrent()
        assertEquals(PlayerState.Preparing, unbounded.stateFlow.value, "no player timer fired within a virtual day")
        advanceTimeBy(2L * 60L * 60L * 1_000L)
        runCurrent()
        loading.join()
        assertEquals(PlayerState.Ready(10_000L), unbounded.stateFlow.value)
        unbounded.release()

        val engine = RecordingPlaybackEngine().apply { loadDelayMs = 5_000L }
        val bounded: AudioPlayer = newPlayer(engine, timeout = 60_000.milliseconds)
        var result: Unit? = Unit
        val wrapped: Job = launch { result = kotlinx.coroutines.withTimeoutOrNull(500L) { bounded.prepare(other) } }
        runCurrent()
        advanceTimeBy(501L)
        runCurrent()
        wrapped.join()
        assertNull(result, "the caller's own deadline expired")
        assertEquals(PlayerState.Idle, bounded.stateFlow.value, "cancellation returns the player to Idle")
        assertEquals(0, engine.releasesDuringLoad)
        bounded.release()
    }
}
