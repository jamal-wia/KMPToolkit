package io.github.jamal_wia.kmptoolkit.audio.player

import java.lang.ref.WeakReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * An engine whose every cell is atomic (the player calls it from its poller's thread) and whose load can be made to
 * fail, to hang cooperatively, or to ignore cancellation until [gate] opens. It never keeps a source.
 */
internal class TrackedEngineAdvP4 : PlaybackEngine {
    val listenerCell: MutableStateFlow<PlaybackEngineListener?> = MutableStateFlow(null)
    val reads: MutableStateFlow<Int> = MutableStateFlow(0)
    val disposeCount: MutableStateFlow<Int> = MutableStateFlow(0)
    val gate: CompletableDeferred<Unit> = CompletableDeferred()

    override fun setListener(listener: PlaybackEngineListener?) {
        listenerCell.value = listener
    }

    override suspend fun load(source: AudioSource) {
        val path: String = (source as AudioSource.File).path
        when {
            path.endsWith("fail") -> throw IllegalStateException(path)
            path.endsWith("hang") -> awaitCancellation()
            path.endsWith("stuck") -> withContext(NonCancellable) { gate.await() }
        }
    }

    override fun start() = Unit
    override fun pause() = Unit
    override fun seekTo(positionMs: Long) = Unit
    override fun setSpeed(speed: Float) = Unit
    override fun setVolume(volume: Float) = Unit
    override fun setLooping(looping: Boolean) = Unit
    override fun durationMs(): Long = 60_000L
    override fun positionMs(): Long {
        reads.update { it + 1 }
        return 0L
    }
    override fun release() = Unit
    override fun dispose() {
        disposeCount.update { it + 1 }
    }
}

/**
 * Unit P round 4, `resource-starvation`, garbage-collection reachability on the JVM.
 *
 * Contract sentences: the lifecycle contract "The instance owns a native handle ... and an internal coroutine that polls the
 * playhead. Neither is reclaimed by garbage collection, so whoever creates a player releases it" (the control: an unreleased
 * playing player stays reachable) and, after `release()`, "[release] ... cancels the position-polling coroutine, and detaches
 * the engine's callbacks" (a released player, its engine and its sources must then be collectable, also after a load that
 * ignored cancellation finally unwound).
 */
class AudioPlayerReachabilityAdvP4Test {

    private fun awaitCollected(label: String, vararg refs: WeakReference<*>) {
        // timing-hygiene-ignore: TH2 bound the garbage-collection loops with a hang bound that fails with its own message
        val started = TimeSource.Monotonic.markNow()
        var rounds = 0
        while (refs.any { it.get() != null } && started.elapsedNow() < 30.seconds) {
            System.gc()
            rounds++
        }
        val alive: List<Int> = refs.indices.filter { refs[it].get() != null }
        assertTrue(alive.isEmpty(), "$label: still reachable after $rounds collections, refs $alive of ${refs.size}")
    }

    private fun assertStillReachable(label: String, vararg refs: WeakReference<*>) {
        repeat(5) { System.gc() }
        val gone: List<Int> = refs.indices.filter { refs[it].get() == null }
        assertTrue(gone.isEmpty(), "$label: control, refs $gone were collected although nothing released them")
    }

    private suspend fun awaitReads(engine: TrackedEngineAdvP4, atLeast: Int) {
        withTimeout(20.seconds) { while (engine.reads.value < atLeast) yield() }
    }

    private class Refs(val player: WeakReference<AudioPlayer>, val engine: WeakReference<TrackedEngineAdvP4>)

    private fun startPlaying(): Refs = runBlocking {
        val engine = TrackedEngineAdvP4()
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(positionUpdateIntervalMs = 2L), Dispatchers.Default)
        player.prepare(AudioSource.File("/m/ok"))
        player.play()
        awaitReads(engine, 5)
        Refs(WeakReference(player), WeakReference(engine))
    }

    /** Releases through the weak handles, so no strong reference to the player or the engine outlives this frame. */
    private fun releaseOf(refs: Refs) {
        val player: AudioPlayer = assertNotNull(refs.player.get(), "player collected before its release")
        val engine: TrackedEngineAdvP4 = assertNotNull(refs.engine.get(), "engine collected before its release")
        player.release()
        assertEquals(1, engine.disposeCount.value, "dispose exactly once")
        assertNull(engine.listenerCell.value, "the engine kept the released player as its listener")
        assertEquals(PlayerState.Idle, player.stateFlow.value)
    }

    @Test
    fun `an unreleased playing player stays reachable and a released one is collected with its engine`() {
        val refs: Refs = startPlaying()
        assertStillReachable("playing player", refs.player, refs.engine)
        releaseOf(refs)
        awaitCollected("released player", refs.player, refs.engine)
    }

    private class StuckRefs(
        val player: WeakReference<AudioPlayer>,
        val engine: WeakReference<TrackedEngineAdvP4>,
        val source: WeakReference<AudioSource>,
        val caller: Job,
        val scope: CoroutineScope,
    )

    private fun releasedDuringStuckLoad(): StuckRefs = runBlocking {
        val engine = TrackedEngineAdvP4()
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = 50.milliseconds), Dispatchers.Default)
        val source: AudioSource = AudioSource.File("/m/stuck")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val caller: Job = scope.launch { player.prepare(source) }
        withTimeout(10.seconds) { while (player.stateFlow.value != PlayerState.Preparing) yield() }
        // The deadline fires (50 ms) but the engine ignores cancellation: the caller stays suspended on the stuck load.
        player.release()
        StuckRefs(WeakReference(player), WeakReference(engine), WeakReference(source), caller, scope)
    }

    @Test
    fun `a player released under a load that ignores cancellation is held only until that load unwinds`() {
        val refs: StuckRefs = releasedDuringStuckLoad()
        assertTrue(refs.caller.isActive, "control: the caller of the stuck load is still suspended")
        assertStillReachable("stuck load", refs.player, refs.engine, refs.source)
        val engine: TrackedEngineAdvP4 = assertNotNull(refs.engine.get())
        assertEquals(0, engine.disposeCount.value, "dispose must wait for the abandoned load to unwind")
        engine.gate.complete(Unit)
        runBlocking { withTimeout(20.seconds) { refs.caller.join() } }
        assertEquals(1, engine.disposeCount.value, "dispose exactly once, after the load unwound")
        refs.scope.coroutineContext[Job]?.cancel()
        // engine is a strong local of this frame: read what is needed, then drop it by leaving the helper
        awaitCollectedAfterUnwind(refs)
    }

    private fun awaitCollectedAfterUnwind(refs: StuckRefs) {
        // `engine` of the caller frame is still on the stack, so only the player and the source are asserted here.
        awaitCollected("player and source after the stuck load unwound", refs.player, refs.source)
    }

    private class Sources(val refs: List<WeakReference<AudioSource>>)

    private fun churn(cycles: Int, player: AudioPlayer, kinds: List<Int>): Sources = runBlocking {
        val refs = mutableListOf<WeakReference<AudioSource>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        for (i in 0 until cycles) {
            val kind: Int = kinds[i % kinds.size]
            val suffix: String = listOf("ok", "fail", "hang", "ok", "hang", "ok")[kind]
            val source: AudioSource = AudioSource.File("/m/$i/$suffix")
            refs += WeakReference(source)
            when (kind) {
                0 -> { player.prepare(source); player.play(); player.pause() }
                1 -> player.prepare(source)
                2 -> player.prepare(source) // times out (hang) with a 5 ms deadline
                3 -> { player.prepare(source); player.unload() }
                4 -> {
                    val job: Job = scope.launch { player.prepare(source) }
                    withTimeout(10.seconds) { while (player.stateFlow.value != PlayerState.Preparing) yield() }
                    job.cancel()
                    job.join()
                }
                else -> {
                    val job: Job = scope.launch { player.prepare(AudioSource.File("/m/$i/replaced-hang")) }
                    withTimeout(10.seconds) { while (player.stateFlow.value != PlayerState.Preparing) yield() }
                    player.prepare(source)
                    job.join()
                }
            }
        }
        scope.coroutineContext[Job]?.cancel()
        Sources(refs)
    }

    private fun assertNoSourceKept(label: String, player: AudioPlayer, sources: Sources) {
        // timing-hygiene-ignore: TH2 bound the garbage-collection loops with a hang bound that fails with its own message
        val started = TimeSource.Monotonic.markNow()
        while (sources.refs.any { it.get() != null } && started.elapsedNow() < 30.seconds) System.gc()
        val alive: Int = sources.refs.count { it.get() != null }
        assertEquals(0, alive, "$label: the player (state ${player.stateFlow.value}) still holds $alive of ${sources.refs.size} sources")
    }

    @Test
    fun `a long lived player keeps none of the sources it loaded failed timed out cancelled or replaced`() {
        val engineA = TrackedEngineAdvP4()
        val shortDeadline: AudioPlayer = createAudioPlayer(
            engineA,
            AudioPlayerConfig(positionUpdateIntervalMs = 2L, loadTimeout = 5.milliseconds),
            Dispatchers.Default,
        )
        val engineB = TrackedEngineAdvP4()
        val longDeadline: AudioPlayer = createAudioPlayer(
            engineB,
            AudioPlayerConfig(positionUpdateIntervalMs = 2L, loadTimeout = 60.seconds),
            Dispatchers.Default,
        )
        val withTimeouts: Sources = churn(200, shortDeadline, listOf(0, 1, 2, 3))
        val withCancels: Sources = churn(200, longDeadline, listOf(0, 1, 4, 5))
        // Control: while a source is still loaded the player does hold it; a held source would show up as alive below.
        val loaded = AudioSource.File("/m/control/ok")
        val loadedRef: WeakReference<AudioSource> = WeakReference(loaded)
        runBlocking { shortDeadline.prepare(loaded) }
        assertTrue(shortDeadline.stateFlow.value is PlayerState.Ready, "control: the control source loaded")
        shortDeadline.unload()
        longDeadline.unload()
        assertNoSourceKept("short deadline player", shortDeadline, withTimeouts)
        assertNoSourceKept("long deadline player", longDeadline, withCancels)
        // The strong local `loaded` is still on this frame: the control that the check tells a held source from a dropped one.
        assertEquals("/m/control/ok", (loaded as AudioSource.File).path)
        assertNotNull(loadedRef.get(), "control: a source the test still holds must stay reachable")
        assertEquals(PlayerState.Idle, shortDeadline.stateFlow.value)
        shortDeadline.release()
        longDeadline.release()
        assertEquals(1, engineA.disposeCount.value)
        assertEquals(1, engineB.disposeCount.value)
    }

    private class CallerMarker : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<CallerMarker>
    }

    private fun prepareUnderMarker(player: AudioPlayer, path: String, cancelAfterStart: Boolean): WeakReference<CallerMarker> = runBlocking {
        val marker = CallerMarker()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + marker)
        val job: Job = scope.launch { player.prepare(AudioSource.File(path)) }
        if (cancelAfterStart) {
            withTimeout(10.seconds) { while (player.stateFlow.value != PlayerState.Preparing) yield() }
            job.cancel()
        }
        job.join()
        scope.coroutineContext[Job]?.cancel()
        WeakReference(marker)
    }

    @Test
    fun `a player does not keep the context of the coroutine that called prepare after the call settled`() {
        val engine = TrackedEngineAdvP4()
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = 60.seconds), Dispatchers.Default)
        val afterSuccess: WeakReference<CallerMarker> = prepareUnderMarker(player, "/m/ok", cancelAfterStart = false)
        assertTrue(player.stateFlow.value is PlayerState.Ready, "control: the load settled on Ready")
        awaitCollected("caller of a prepare that settled on Ready", afterSuccess)
        val afterFailure: WeakReference<CallerMarker> = prepareUnderMarker(player, "/m/fail", cancelAfterStart = false)
        assertTrue(player.stateFlow.value is PlayerState.Error, "control: the load settled on Error")
        awaitCollected("caller of a prepare that settled on Error", afterFailure)
        // The caller that is cancelled mid-load is the SUSPECT P4-CANCELLED-CALLER (suspects/r4-CANCELLED-CALLER.kt), not asserted here.
        player.release()
        assertEquals(1, engine.disposeCount.value)
    }
}
