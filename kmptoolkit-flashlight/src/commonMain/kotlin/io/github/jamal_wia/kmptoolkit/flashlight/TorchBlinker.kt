package io.github.jamal_wia.kmptoolkit.flashlight

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The blink loop both platform [Flashlight]s share, and the one place their thread-safety is
 * decided.
 *
 * The platforms differ only in how the torch is switched — that is [setTorch]. Everything that can
 * go wrong between two callers lives here, once:
 *
 * - **Concurrent [start]s cannot orphan a loop.** The running job is swapped with getAndUpdate, so whichever
 *   call lands second always sees, and cancels, the job the first one installed. With a plain field,
 *   two starts racing could both read the same old job and each install their own — leaving one loop
 *   blinking that no [stop] could reach.
 * - **Nothing clips a new pattern's first flash.** A cancelled loop turns the torch off in its
 *   `finally`, and on a multi-threaded dispatcher that can run after the next loop has already
 *   switched it on. So every job this class installs — a loop from [start], and the switch-off from
 *   [stop] — first waits for the job it replaced to finish, and a [start] after a [stop] waits for the
 *   stop's switch-off in turn. The wait cannot be cut short by the waiting job being replaced itself:
 *   otherwise the job after it would stop waiting for the one still pending.
 * - **[stop] ends dark.** It switches the torch off at once, and again once the loop it cancelled has
 *   finished — a loop that was mid-"on" reaches its own `finally` at the next `delay`.
 *
 * The last call wins: a [stop] racing a [start] from another thread leaves the torch in whichever
 * state the later of the two asked for.
 *
 * @param scope where the jobs run. Owned by the caller; nothing here cancels it.
 * @param setTorch switches the torch. May throw: this class swallows every [Exception] it raises, so
 * neither [start] nor [stop] nor a running loop is ever ended by a refused switch.
 */
internal class TorchBlinker(
    private val scope: CoroutineScope,
    private val setTorch: (on: Boolean) -> Unit,
) {

    /**
     * Every switch goes through here: a platform that refuses the torch (any exception, not only the ones
     * its adapter knows) is a cue lost, never a throw out of [stop] and never an uncaught exception that
     * ends a blink loop on its dispatcher thread. [Error]s are not caught.
     */
    private val switchTorch: (on: Boolean) -> Unit = { on: Boolean ->
        try {
            setTorch(on)
        } catch (_: Exception) {
            // The system refused; nothing to recover. The next cycle asks again.
        }
    }

    /**
     * The most recently installed job; [isLoop] tells a blink loop from a stop's switch-off. A plain
     * class: [current] swaps with `equals`, so identity equality keeps every install distinct.
     */
    private class Phase(val job: Job, val isLoop: Boolean)

    private val current: MutableStateFlow<Phase?> = MutableStateFlow(null)

    /** Whether a blink loop is installed and has not finished. For tests; not part of any contract. */
    val isBlinking: Boolean
        get() = current.value?.let { phase: Phase -> phase.isLoop && phase.job.isActive } == true

    fun start(pattern: FlashPattern) {
        install(isLoop = true) {
            try {
                while (isActive) {
                    switchTorch(true)
                    delay(pattern.on)
                    switchTorch(false)
                    delay(pattern.off)
                }
            } finally {
                // Cancellation lands mid-cycle as often as not; the torch must never be left burning.
                switchTorch(false)
            }
        }
    }

    fun stop() {
        switchTorch(false)
        install(isLoop = false) { switchTorch(false) }
    }

    /**
     * Launches [body] to run once the job it replaces has finished, and makes it the current job.
     *
     * The job cannot know what it replaced until the swap has happened, and the swap needs the job — so
     * the predecessor is handed over through a deferred rather than captured.
     */
    private fun install(isLoop: Boolean, body: suspend CoroutineScope.() -> Unit) {
        val predecessor: CompletableDeferred<Job?> = CompletableDeferred()
        // UNDISPATCHED so the job is inside its non-cancellable wait before this function returns. A job
        // replaced before a dispatcher ever ran it would otherwise never start at all — and finish at
        // once, releasing its own successor without having waited for anything.
        val job: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) { predecessor.await()?.cancelAndJoin() }
            body()
        }
        val phase = Phase(job, isLoop) // built outside the lambda: getAndUpdate may rerun it under contention
        val previous: Phase? = current.getAndUpdate { phase }
        previous?.job?.cancel()
        predecessor.complete(previous?.job)
    }
}
