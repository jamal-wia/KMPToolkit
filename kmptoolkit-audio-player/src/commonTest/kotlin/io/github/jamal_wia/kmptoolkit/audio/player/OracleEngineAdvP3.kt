package io.github.jamal_wia.kmptoolkit.audio.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/**
 * Unit P round 3 test double: a [PlaybackEngine] that keeps no opinion but writes down every breach of the engine contract
 * the player is responsible for ("never two at once", "the player never runs two loads on one engine at once", "dispose
 * exactly once, last, nothing is called afterwards", no transport call while nothing is loaded). Every field is an atomic
 * cell ([MutableStateFlow]) because the player calls it from several real threads and the test reads it from another one.
 */
internal class OracleEngine(val duration: Long = 10_000L) : PlaybackEngine {

    /** What [load] does for a path: how long it takes in real milliseconds and whether it throws. */
    class LoadPlan(val delayMs: Long, val fails: Boolean = false)

    /** Set before the player is driven by more than one thread. */
    var plan: (String) -> LoadPlan = { LoadPlan(0L) }

    val violations: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
    /** Reads the player made on an engine that held nothing (harmless, but a transition that should have stopped went on). */
    val softReads: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
    private val inCall: MutableStateFlow<Int> = MutableStateFlow(0)
    val loadsInFlight: MutableStateFlow<Int> = MutableStateFlow(0)
    val maxLoads: MutableStateFlow<Int> = MutableStateFlow(0)
    val loadCount: MutableStateFlow<Int> = MutableStateFlow(0)

    /** A source is loaded (the engine's `load` returned and `release` has not run since). */
    val holding: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /** The last transport call was `start` (cleared by `pause`, `release`, a load). */
    val started: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val position: MutableStateFlow<Long> = MutableStateFlow(0L)
    val disposed: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val disposeCount: MutableStateFlow<Int> = MutableStateFlow(0)
    val releaseCount: MutableStateFlow<Int> = MutableStateFlow(0)
    val appliedVolume: MutableStateFlow<Float> = MutableStateFlow(1f)
    val appliedLooping: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val appliedSpeed: MutableStateFlow<Float> = MutableStateFlow(1f)
    val lastLoaded: MutableStateFlow<String> = MutableStateFlow("")
    val listenerCell: MutableStateFlow<PlaybackEngineListener?> = MutableStateFlow(null)

    /** The listener installed first: what a platform thread that outlives `unload` keeps calling. */
    val firstListener: MutableStateFlow<PlaybackEngineListener?> = MutableStateFlow(null)

    /** A path containing `gated` waits on this inside [load], after its delay: a load the test holds open. */
    val gate: CompletableDeferred<Unit> = CompletableDeferred()

    /** True when the test makes the engine call the player from inside its own calls (nested engine calls are then expected). */
    var allowNested: Boolean = false

    /**
     * When set, asked before each transport, setting and read call (never `load`, `release`, `dispose`, `setListener`): true
     * makes the call throw [Refused] before it has any effect, like a platform that refuses a call it cannot honour.
     */
    var refuse: ((String) -> Boolean)? = null

    class Refused(name: String) : IllegalStateException("refused $name")

    /** Runs inside the named call, on the player's thread, after the call did its work: a re-entrancy seam. */
    var inside: ((String) -> Unit)? = null

    fun violate(message: String) {
        violations.update { if (it.size < 30) it + message else it }
    }

    private inline fun <T> call(name: String, needsSource: Boolean = true, block: () -> T): T {
        if (disposed.value) violate("$name after dispose")
        if (inCall.getAndUpdate { it + 1 } != 0 && !allowNested) violate("$name overlapped another engine call")
        try {
            if (needsSource && !holding.value) {
                // A read on an engine that holds nothing is tolerated by the contract (it answers 0): recorded apart.
                if (name == "positionMs" || name == "durationMs") softReads.update { if (it.size < 30) it + name else it } else violate("$name while nothing is loaded")
            }
            if (needsSource && loadsInFlight.value > 0) violate("$name during a load")
            if (needsSource && refuse?.invoke(name) == true) throw Refused(name)
            // The call does its work first, then calls back: the nested call is the later event, as on a platform.
            val result: T = block()
            inside?.invoke(name)
            return result
        } finally {
            inCall.update { it - 1 }
        }
    }

    override fun setListener(listener: PlaybackEngineListener?) = call("setListener", needsSource = false) {
        listenerCell.value = listener
        if (listener != null && firstListener.value == null) firstListener.value = listener
    }

    override suspend fun load(source: AudioSource) {
        val path: String = (source as AudioSource.File).path
        if (disposed.value) violate("load after dispose")
        if (loadsInFlight.getAndUpdate { it + 1 } != 0) violate("two loads at once")
        maxLoads.update { maxOf(it, loadsInFlight.value) }
        loadCount.update { it + 1 }
        if (holding.value) violate("load started over a source that was never released")
        try {
            val chosen: LoadPlan = plan(path)
            if (chosen.delayMs > 0L) delay(chosen.delayMs)
            if (path.contains("gated")) gate.await()
            if (chosen.fails) throw IllegalStateException("load failed: $path")
            lastLoaded.value = path
            position.value = 0L
            started.value = false
            holding.value = true
        } finally {
            loadsInFlight.update { it - 1 }
        }
    }

    override fun start() = call("start") { started.value = true }

    override fun pause() = call("pause") { started.value = false }

    override fun seekTo(positionMs: Long) = call("seekTo") {
        if (positionMs < 0L || positionMs > duration) violate("seekTo($positionMs) outside 0..$duration")
        position.value = positionMs
    }

    override fun setSpeed(speed: Float) = call("setSpeed") {
        if (speed.isNaN() || speed < 0f) violate("setSpeed($speed)")
        appliedSpeed.value = speed
    }

    override fun setVolume(volume: Float) = call("setVolume") {
        if (volume.isNaN() || volume < 0f || volume > 1f) violate("setVolume($volume)")
        appliedVolume.value = volume
    }

    override fun setLooping(looping: Boolean) = call("setLooping") { appliedLooping.value = looping }

    override fun durationMs(): Long = call("durationMs") { duration }

    override fun positionMs(): Long = call("positionMs") {
        if (started.value) position.update { minOf(duration, it + 3L) }
        position.value
    }

    override fun release() = call("release", needsSource = false) {
        if (loadsInFlight.value > 0) violate("release during a load")
        releaseCount.update { it + 1 }
        holding.value = false
        started.value = false
        position.value = 0L
    }

    override fun dispose() = call("dispose", needsSource = false) {
        if (disposeCount.getAndUpdate { it + 1 } != 0) violate("dispose ran twice")
        if (holding.value) violate("dispose with a source still loaded")
        disposed.value = true
    }

    /** Reports from the calling thread, through the listener the player installed first. */
    fun reportCompleted() {
        firstListener.value?.onCompleted()
    }

    fun reportFailed(cause: Throwable) {
        firstListener.value?.onFailed(cause)
    }

    fun reportBuffering(isBuffering: Boolean) {
        firstListener.value?.onBufferingChanged(isBuffering)
    }
}
